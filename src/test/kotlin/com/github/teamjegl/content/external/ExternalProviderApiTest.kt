package com.github.teamjegl.content.external

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.event.ContentEventContract
import com.github.teamjegl.content.shared.domain.newId
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExternalProviderApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val reader = MockIssuer.user("content.catalog:read")
        private val user = MockIssuer.user(RW)
        private val other = MockIssuer.user(RW)
        private val reviewer = MockIssuer.user("$RW content.review:manage", mfa = true)

        @BeforeEach
        fun resetMocks() {
            tmdbServer.resetAll()
            musicBrainzServer.resetAll()
            aniListServer.resetAll()
        }

        @Test
        fun `policy listing exposes tmdb, musicbrainz and default-off anilist while excluding spotify`() {
            val response = call("GET", "/api/v1/external-providers", reader)
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ExternalProviderList", response.body())).isEmpty()
            val items = json.readTree(response.body()).path("items").associateBy { it.path("provider").asText() }
            assertThat(items.keys).containsExactlyInAnyOrder("tmdb", "musicbrainz", "anilist")
            assertThat(items.keys).doesNotContain("spotify")

            assertPolicy(items.getValue("tmdb"), enabled = true, mode = "CATALOG_PERSIST")
            assertPolicy(items.getValue("musicbrainz"), enabled = true, mode = "CATALOG_PERSIST")
            assertPolicy(items.getValue("anilist"), enabled = false, mode = "DETAIL_ONLY_NO_STORE")
        }

        @Test
        fun `tmdb search and detail normalize movie and animation results against mock server`() {
            stubTmdbSearchAndDetail()

            val movieSearch =
                call("GET", "/api/v1/external-providers/tmdb/search?query=fight&categoryKey=movie", reader)
            assertThat(movieSearch.statusCode()).describedAs(movieSearch.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ExternalContentSearchPage", movieSearch.body())).isEmpty()
            assertThat(json.readTree(movieSearch.body()).at("/items/0/externalId").asText()).isEqualTo("movie:550")

            val animePath = "/api/v1/external-providers/tmdb/search?query=anime&categoryKey=animation"
            val animeSearch = call("GET", animePath, reader)
            assertThat(animeSearch.statusCode()).isEqualTo(200)
            val animeBody = json.readTree(animeSearch.body())
            assertThat(animeBody.path("items")).hasSize(1)
            assertThat(animeBody.at("/items/0/externalId").asText()).isEqualTo("tv:209867")
            assertThat(animeBody.at("/items/0/categoryKey").asText()).isEqualTo("animation")

            val detail = call("GET", "/api/v1/external-providers/tmdb/items/movie:550", reader)
            assertThat(detail.statusCode()).describedAs(detail.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ExternalContentDetail", detail.body())).isEmpty()
            assertThat(detail.headers().firstValue("Cache-Control")).hasValue("no-store")
            assertThat(json.readTree(detail.body()).path("persisted").asBoolean()).isFalse()
        }

        @Test
        fun `tmdb import auto-approves, emits v2 event, replays idempotently and rejects duplicates`() {
            stubTmdbSearchAndDetail()
            val key = newId().toString()
            val importBody = """{"externalId":"movie:550","categoryKey":"movie","visibility":"PUBLIC"}"""
            val imported = importFrom("tmdb", importBody, user, key)
            assertThat(imported.statusCode()).describedAs(imported.body()).isEqualTo(201)
            assertThat(OpenApiContract.violations("Content", imported.body())).isEmpty()
            assertThat(imported.headers().firstValue("ETag")).hasValue("\"1\"")

            val content = json.readTree(imported.body())
            val contentId = content.path("contentId").asText()
            assertThat(content.path("reviewStatus").asText()).isEqualTo("APPROVED")
            assertThat(content.at("/externalIds/0/provider").asText()).isEqualTo("tmdb")
            assertThat(content.at("/externalIds/0/id").asText()).isEqualTo("movie:550")
            assertThat(content.at("/attributes/runtimeMinutes").asInt()).isEqualTo(139)

            assertThat(call("GET", "/api/v1/contents/$contentId", other).statusCode()).isEqualTo(200)
            val byExternal = call("GET", "/api/v1/external-content-ids?provider=tmdb&externalId=movie:550", other)
            assertThat(byExternal.statusCode()).isEqualTo(200)
            assertThat(json.readTree(byExternal.body()).path("contentId").asText()).isEqualTo(contentId)

            val registered = events(contentId).single()
            assertThat(ContentEventContract.violations(REGISTERED, registered)).isEmpty()
            assertThat(registered.at("/data/reviewStatus").asText()).isEqualTo("APPROVED")

            val beforeCalls = tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/550"))).size
            val replayed = importFrom("tmdb", importBody, user, key)
            assertThat(replayed.statusCode()).isEqualTo(201)
            assertThat(json.readTree(replayed.body())).isEqualTo(content)
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/550")))).hasSize(beforeCalls)

            val mismatch = importFrom("tmdb", """{"externalId":"movie:550"}""", user, key)
            assertProblem(mismatch, 422, "IDEMPOTENCY_KEY_MISMATCH")
            assertProblem(importFrom("tmdb", importBody, other, newId().toString()), 409, "CONTENT_EXTERNAL_ID_EXISTS")
        }

        @Test
        fun `imported content blocks edits to all fields including visibility and parentId`() {
            val movieId = 551
            tmdbServer.stubFor(
                get(urlPathEqualTo("/movie/$movieId"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .willReturn(okJson(TMDB_MOVIE_DETAIL_JSON.replace("550", "$movieId"))),
            )
            val parentResponse = registerManual("""{"categoryKey":"series","title":"상위 시리즈"}""")
            assertThat(parentResponse.statusCode()).describedAs(parentResponse.body()).isEqualTo(201)
            val parentId = json.readTree(parentResponse.body()).path("contentId").asText()

            val imported = importFrom("tmdb", """{"externalId":"movie:$movieId"}""", user, newId().toString())
            assertThat(imported.statusCode()).describedAs(imported.body()).isEqualTo(201)
            val contentId = json.readTree(imported.body()).path("contentId").asText()

            // Mutating any field (provider-derived fields, parentId, visibility) fails with 409.
            for (patchBody in listOf(
                """{"title":"임의로 바꾼 제목","description":"조작 설명","categoryKey":"book"}""",
                """{"title":"임의로 바꾼 제목"}""",
                """{"originalTitle":"Tampered"}""",
                """{"description":"조작 설명"}""",
                """{"categoryKey":"series"}""",
                """{"releaseDate":"2020-01-01"}""",
                """{"tags":["조작태그"]}""",
                """{"attributes":{"runtimeMinutes":999}}""",
                """{"externalIds":[]}""",
                """{"visibility":"PRIVATE"}""",
                """{"visibility":"PUBLIC"}""",
                """{"parentId":"$parentId"}""",
                """{"parentId":null}""",
                """{"parentId":"${newId()}"}""",
            )) {
                val blocked = patch(contentId, patchBody, user)
                assertProblem(blocked, 409, "CONTENT_IMPORTED_FIELDS_IMMUTABLE")
            }

            val stillOriginal = json.readTree(call("GET", "/api/v1/contents/$contentId", user).body())
            assertThat(stillOriginal.path("version").asInt()).isEqualTo(1)
            assertThat(stillOriginal.path("reviewStatus").asText()).isEqualTo("APPROVED")
            assertThat(stillOriginal.path("visibility").asText()).isEqualTo("PUBLIC")
            assertThat(stillOriginal.path("parentId").isNull).isTrue()
            assertThat(stillOriginal.path("title").asText()).isEqualTo("파이트 클럽")
            assertThat(stillOriginal.path("categoryKey").asText()).isEqualTo("movie")

            // Other users can still access the public imported content and resolve it by external ID.
            assertThat(call("GET", "/api/v1/contents/$contentId", other).statusCode()).isEqualTo(200)
            val byExternal = call("GET", "/api/v1/external-content-ids?provider=tmdb&externalId=movie:$movieId", other)
            assertThat(byExternal.statusCode()).describedAs(byExternal.body()).isEqualTo(200)
            assertThat(json.readTree(byExternal.body()).path("contentId").asText()).isEqualTo(contentId)
        }

        @Test
        fun `private import is rejected and provider id cannot be squatted as private`() {
            val movieId = 555
            tmdbServer.stubFor(
                get(urlPathEqualTo("/movie/$movieId"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .willReturn(okJson(TMDB_MOVIE_DETAIL_JSON.replace("550", "$movieId"))),
            )

            // OpenAPI contract and API both reject PRIVATE visibility on import without outbound calls.
            val privateBody = """{"externalId":"movie:$movieId","visibility":"PRIVATE"}"""
            assertThat(OpenApiContract.violations("ExternalContentImportRequest", privateBody)).isNotEmpty()
            assertThat(
                OpenApiContract.violations("ExternalContentImportRequest", """{"externalId":"movie:$movieId"}"""),
            ).isEmpty()
            assertThat(
                OpenApiContract.violations(
                    "ExternalContentImportRequest",
                    """{"externalId":"movie:$movieId","visibility":"PUBLIC"}""",
                ),
            ).isEmpty()

            val rejectedPrivate = importFrom("tmdb", privateBody, user, newId().toString())
            assertProblem(rejectedPrivate, 400, "VALIDATION_FAILED")
            assertThat(rejectedPrivate.body()).contains("\"/visibility\"", "\"ENUM\"")
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/$movieId")))).isEmpty()

            val rejectedType =
                importFrom("tmdb", """{"externalId":"movie:$movieId","visibility":null}""", user, newId().toString())
            assertProblem(rejectedType, 400, "VALIDATION_FAILED")
            assertThat(rejectedType.body()).contains("\"/visibility\"", "\"TYPE\"")
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/$movieId")))).isEmpty()

            // Public import succeeds and remains permanently PUBLIC.
            val imported = importFrom("tmdb", """{"externalId":"movie:$movieId"}""", user, newId().toString())
            assertThat(imported.statusCode()).describedAs(imported.body()).isEqualTo(201)
            val contentId = json.readTree(imported.body()).path("contentId").asText()
            assertThat(json.readTree(imported.body()).path("visibility").asText()).isEqualTo("PUBLIC")
            assertThat(json.readTree(imported.body()).path("reviewStatus").asText()).isEqualTo("APPROVED")

            // Registrant cannot hide the imported item or attach it under a parent.
            assertProblem(
                patch(contentId, """{"visibility":"PRIVATE"}""", user),
                409,
                "CONTENT_IMPORTED_FIELDS_IMMUTABLE",
            )
            assertProblem(
                patch(contentId, """{"parentId":"${newId()}"}""", user),
                409,
                "CONTENT_IMPORTED_FIELDS_IMMUTABLE",
            )

            // Another user sees the existing public item by external ID and receives 409 on duplicate import.
            val resolved = call("GET", "/api/v1/external-content-ids?provider=tmdb&externalId=movie:$movieId", other)
            assertThat(resolved.statusCode()).describedAs(resolved.body()).isEqualTo(200)
            assertThat(json.readTree(resolved.body()).path("contentId").asText()).isEqualTo(contentId)
            assertThat(json.readTree(resolved.body()).path("visibility").asText()).isEqualTo("PUBLIC")

            val duplicateImport = importFrom("tmdb", """{"externalId":"movie:$movieId"}""", other, newId().toString())
            assertProblem(duplicateImport, 409, "CONTENT_EXTERNAL_ID_EXISTS")
        }

        @Test
        fun `import rejects category override to another category but allows active subcategory`() {
            val movieId = 552
            tmdbServer.stubFor(
                get(urlPathEqualTo("/movie/$movieId"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .willReturn(okJson(TMDB_MOVIE_DETAIL_JSON.replace("550", "$movieId"))),
            )
            // Unsupported category fails fast without calling TMDB.
            val unsupportedBody = """{"externalId":"movie:$movieId","categoryKey":"music"}"""
            val unsupported = importFrom("tmdb", unsupportedBody, user, newId().toString())
            assertProblem(unsupported, 400, "VALIDATION_FAILED")
            assertThat(unsupported.body()).contains("\"/categoryKey\"", "\"UNSUPPORTED\"")
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/$movieId")))).isEmpty()

            // Provider-supported but mismatched category (animation or series for a non-animation movie) is rejected.
            for (wrongCategory in listOf("animation", "series")) {
                val mismatch =
                    importFrom(
                        "tmdb",
                        """{"externalId":"movie:$movieId","categoryKey":"$wrongCategory"}""",
                        user,
                        newId().toString(),
                    )
                assertProblem(mismatch, 400, "VALIDATION_FAILED")
                assertThat(mismatch.body()).contains("\"/categoryKey\"", "\"CATEGORY_MISMATCH\"")
            }

            // An active subcategory of movie is allowed.
            val subcategory = "indie-movie-${newId().toString().takeLast(8)}"
            db
                .sql(
                    """
                    INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                    VALUES (:id, :key, 'movie', '{"ko-KR":"독립영화"}'::jsonb, TRUE, now(), now())
                    """.trimIndent(),
                ).param("id", newId())
                .param("key", subcategory)
                .update()
            val allowed =
                importFrom(
                    "tmdb",
                    """{"externalId":"movie:$movieId","categoryKey":"$subcategory"}""",
                    user,
                    newId().toString(),
                )
            assertThat(allowed.statusCode()).describedAs(allowed.body()).isEqualTo(201)
            val body = json.readTree(allowed.body())
            assertThat(body.path("categoryKey").asText()).isEqualTo(subcategory)
            assertThat(body.path("reviewStatus").asText()).isEqualTo("APPROVED")
        }

        @Test
        fun `manual writes cannot squat on catalog-persist provider ids and rejection releases external ids`() {
            // Manual create/patch cannot claim tmdb or musicbrainz IDs.
            val manualTmdb =
                registerManual(
                    """{"categoryKey":"movie","title":"squat","externalIds":[{"provider":"tmdb","id":"movie:9001"}]}""",
                )
            assertProblem(manualTmdb, 400, "VALIDATION_FAILED")
            assertThat(manualTmdb.body()).contains("\"/externalIds/0/provider\"", "\"IMPORT_ONLY\"")

            val mbid = "22222222-3333-4444-5555-666666666666"
            val manualMbBody =
                """{"categoryKey":"music","title":"squat",""" +
                    """"externalIds":[{"provider":"musicbrainz","id":"$mbid"}]}"""
            val manualMb = registerManual(manualMbBody)
            assertProblem(manualMb, 400, "VALIDATION_FAILED")
            assertThat(manualMb.body()).contains("\"/externalIds/0/provider\"", "\"IMPORT_ONLY\"")

            val plain = registerManual("""{"categoryKey":"movie","title":"plain"}""")
            val plainId = json.readTree(plain.body()).path("contentId").asText()
            val patchTmdb = patch(plainId, """{"externalIds":[{"provider":"tmdb","id":"movie:9001"}]}""", user)
            assertProblem(patchTmdb, 400, "VALIDATION_FAILED")
            assertThat(patchTmdb.body()).contains("\"/externalIds/0/provider\"", "\"IMPORT_ONLY\"")

            // Manual registration with non-managed external ID releases it upon REJECT.
            val externalKey = "isbn-${newId()}"
            val pendingBody =
                """{"categoryKey":"book","title":"pending book",""" +
                    """"externalIds":[{"provider":"sample","id":"$externalKey"}]}"""
            val pending = registerManual(pendingBody)
            assertThat(pending.statusCode()).isEqualTo(201)
            val rejectedId = json.readTree(pending.body()).path("contentId").asText()

            val rejected =
                call(
                    "POST",
                    "/api/v1/contents/$rejectedId/review-decisions",
                    reviewer,
                    """{"decision":"REJECT","reasonCode":null}""",
                    headers = mapOf("Idempotency-Key" to newId().toString()),
                )
            assertThat(rejected.statusCode()).describedAs(rejected.body()).isEqualTo(200)
            assertThat(json.readTree(rejected.body()).path("reviewStatus").asText()).isEqualTo("REJECTED")
            assertThat(json.readTree(rejected.body()).path("externalIds")).isEmpty()

            assertProblem(
                call("GET", "/api/v1/external-content-ids?provider=sample&externalId=$externalKey", user),
                404,
                "CONTENT_NOT_FOUND",
            )
            val reattach =
                patch(rejectedId, """{"externalIds":[{"provider":"sample","id":"$externalKey"}]}""", user)
            assertProblem(reattach, 409, "CONTENT_REJECTED_EXTERNAL_ID_FORBIDDEN")

            val reclaimedBody =
                """{"categoryKey":"book","title":"valid book",""" +
                    """"externalIds":[{"provider":"sample","id":"$externalKey"}]}"""
            val reclaimed =
                call(
                    "POST",
                    "/api/v1/contents",
                    other,
                    reclaimedBody,
                    headers = mapOf("Idempotency-Key" to newId().toString()),
                )
            assertThat(reclaimed.statusCode()).describedAs(reclaimed.body()).isEqualTo(201)
        }

        @Test
        fun `musicbrainz search and auto-approved import work with non-commercial user agent`() {
            val mbid = "11111111-2222-3333-4444-555555555555"
            stubMusicBrainz(mbid)

            val searchPath = "/api/v1/external-providers/musicbrainz/search?query=Sample&categoryKey=music"
            val search = call("GET", searchPath, reader)
            assertThat(search.statusCode()).describedAs(search.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ExternalContentSearchPage", search.body())).isEmpty()
            val summary = json.readTree(search.body()).at("/items/0")
            assertThat(summary.path("externalId").asText()).isEqualTo(mbid)
            assertThat(summary.path("releaseDate").isNull).isTrue()
            assertThat(summary.at("/attributes/firstReleaseDate").asText()).isEqualTo("2024-05")
            assertThat(summary.at("/attributes/artist").asText()).isEqualTo("Example Band")

            val imported = importFrom("musicbrainz", """{"externalId":"$mbid"}""", user, newId().toString())
            assertThat(imported.statusCode()).describedAs(imported.body()).isEqualTo(201)
            assertThat(OpenApiContract.violations("Content", imported.body())).isEmpty()
            val body = json.readTree(imported.body())
            assertThat(body.path("categoryKey").asText()).isEqualTo("music")
            assertThat(body.path("reviewStatus").asText()).isEqualTo("APPROVED")
            assertThat(body.path("releaseDate").asText()).isEqualTo("2024-05-10")
            assertThat(body.path("tags").map { it.asText() }).containsExactly("indie rock")
        }

        @Test
        fun `anilist is disabled by default without outbound calls and never allows search or storage`() {
            aniListServer.stubFor(post(anyUrl()).willReturn(okJson("""{"data":{"Media":{"id":154587}}}""")))

            assertProblem(
                call("GET", "/api/v1/external-providers/anilist/items/154587", reader),
                503,
                "EXTERNAL_PROVIDER_DISABLED",
            )
            assertThat(aniListServer.findAll(postRequestedFor(anyUrl()))).isEmpty()
            assertProblem(
                call("GET", "/api/v1/external-providers/anilist/search?query=anime", reader),
                422,
                "EXTERNAL_PROVIDER_DETAIL_ONLY",
            )
            assertProblem(
                importFrom("anilist", """{"externalId":"154587"}""", user, newId().toString()),
                422,
                "EXTERNAL_PROVIDER_NOT_STORABLE",
            )
            assertThat(aniListServer.findAll(postRequestedFor(anyUrl()))).isEmpty()
        }

        @Test
        fun `spotify is excluded across all external endpoints`() {
            assertProblem(
                call("GET", "/api/v1/external-providers/spotify/search?query=rock", reader),
                422,
                "EXTERNAL_PROVIDER_EXCLUDED",
            )
            assertProblem(
                call("GET", "/api/v1/external-providers/spotify/items/track123", reader),
                422,
                "EXTERNAL_PROVIDER_EXCLUDED",
            )
            assertProblem(
                importFrom("spotify", """{"externalId":"track123"}""", user, newId().toString()),
                422,
                "EXTERNAL_PROVIDER_EXCLUDED",
            )
        }

        @Test
        fun `spotify and anilist cannot be persisted through manual writes or direct sql`() {
            val spotifyBody =
                """{"categoryKey":"music","title":"blocked","externalIds":[{"provider":"spotify","id":"sp-1"}]}"""
            val spotifyRes = registerManual(spotifyBody)
            assertProblem(spotifyRes, 400, "VALIDATION_FAILED")
            assertThat(spotifyRes.body()).contains("\"/externalIds/0/provider\"", "\"EXCLUDED\"")

            val anilistBody =
                """{"categoryKey":"animation","title":"no-store","externalIds":[{"provider":"anilist","id":"154"}]}"""
            val anilistRes = registerManual(anilistBody)
            assertProblem(anilistRes, 400, "VALIDATION_FAILED")
            assertThat(anilistRes.body()).contains("\"/externalIds/0/provider\"", "\"NOT_STORABLE\"")

            val manual = registerManual("""{"categoryKey":"music","title":"db guard"}""")
            val contentId = json.readTree(manual.body()).path("contentId").asText()
            for (forbiddenProvider in listOf("spotify", "anilist")) {
                assertThrows<DataIntegrityViolationException> {
                    db
                        .sql(
                            """
                            INSERT INTO content_external_id (provider, external_id, content_id, position)
                            VALUES (:provider, 'blocked-id', CAST(:contentId AS uuid), 0)
                            """.trimIndent(),
                        ).param("provider", forbiddenProvider)
                        .param("contentId", contentId)
                        .update()
                }
            }
        }

        @Test
        fun `provider errors, validation and security scopes are enforced`() {
            assertProblem(call("GET", "/api/v1/external-providers", null), 401, "AUTH_UNAUTHENTICATED")
            assertProblem(
                call("GET", "/api/v1/external-providers", MockIssuer.user("content.catalog:write")),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                call("GET", "/api/v1/external-providers", MockIssuer.service("svc-bff", RW)),
                403,
                "AUTH_FORBIDDEN",
            )
            assertProblem(
                importFrom("tmdb", """{"externalId":"movie:550"}""", reader, newId().toString()),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                call("GET", "/api/v1/external-providers/unknown/search?query=a", reader),
                404,
                "RESOURCE_NOT_FOUND",
            )
            assertProblem(call("GET", "/api/v1/external-providers/tmdb/search", reader), 400, "VALIDATION_FAILED")
            assertProblem(
                call("GET", "/api/v1/external-providers/tmdb/search?query=a&categoryKey=music", reader),
                400,
                "VALIDATION_FAILED",
            )
            assertProblem(
                call("GET", "/api/v1/external-providers/tmdb/items/invalid-id", reader),
                400,
                "VALIDATION_FAILED",
            )

            tmdbServer.stubFor(get(urlPathEqualTo("/movie/999999")).willReturn(aResponse().withStatus(404)))
            assertProblem(
                call("GET", "/api/v1/external-providers/tmdb/items/movie:999999", reader),
                404,
                "EXTERNAL_CONTENT_NOT_FOUND",
            )
            tmdbServer.stubFor(get(urlPathEqualTo("/movie/888888")).willReturn(aResponse().withStatus(503)))
            assertProblem(
                call("GET", "/api/v1/external-providers/tmdb/items/movie:888888", reader),
                503,
                "DEPENDENCY_UNAVAILABLE",
            )
        }

        private fun assertPolicy(
            node: JsonNode,
            enabled: Boolean,
            mode: String,
        ) {
            assertThat(node.path("enabled").asBoolean()).isEqualTo(enabled)
            assertThat(node.path("usageMode").asText()).isEqualTo(mode)
            assertThat(node.path("nonCommercialOnly").asBoolean()).isTrue()
        }

        private fun stubTmdbSearchAndDetail() {
            tmdbServer.stubFor(
                get(urlPathEqualTo("/search/movie"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .withQueryParam("query", equalTo("fight"))
                    .willReturn(okJson(TMDB_MOVIE_SEARCH_JSON)),
            )
            tmdbServer.stubFor(
                get(urlPathEqualTo("/search/multi"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .willReturn(okJson(TMDB_MULTI_SEARCH_JSON)),
            )
            tmdbServer.stubFor(
                get(urlPathEqualTo("/movie/550"))
                    .withHeader("Authorization", equalTo("Bearer $TEST_TMDB_KEY"))
                    .willReturn(okJson(TMDB_MOVIE_DETAIL_JSON)),
            )
        }

        private fun stubMusicBrainz(mbid: String) {
            musicBrainzServer.stubFor(
                get(urlPathEqualTo("/release-group"))
                    .withHeader("User-Agent", equalTo(MB_USER_AGENT))
                    .withQueryParam("fmt", equalTo("json"))
                    .willReturn(okJson(musicBrainzSearchJson(mbid))),
            )
            musicBrainzServer.stubFor(
                get(urlPathEqualTo("/release-group/$mbid"))
                    .withHeader("User-Agent", equalTo(MB_USER_AGENT))
                    .withQueryParam("fmt", equalTo("json"))
                    .willReturn(okJson(musicBrainzDetailJson(mbid))),
            )
        }

        private fun importFrom(
            provider: String,
            body: String,
            token: String,
            key: String,
        ) = call(
            "POST",
            "/api/v1/external-providers/$provider/imports",
            token,
            body,
            headers = mapOf("Idempotency-Key" to key, "traceparent" to TRACEPARENT),
        )

        private fun registerManual(body: String) =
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
            token: String,
        ) = call(
            "PATCH",
            "/api/v1/contents/$id",
            token,
            body,
            contentType = "application/merge-patch+json",
        )

        private fun events(id: String): List<JsonNode> =
            db
                .sql("SELECT payload FROM outbox_event WHERE partition_key = ? ORDER BY sequence_number")
                .param(id)
                .query(String::class.java)
                .list()
                .map(json::readTree)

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
            private const val REGISTERED = "content.catalog.item-registered.v2"
            private const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            private const val TEST_TMDB_KEY = "mock-tmdb-token-value"
            private const val MB_USER_AGENT = "kkyal-content-service/0.1.0 (non-commercial)"

            private val tmdbServer = WireMockServer(options().dynamicPort()).apply { start() }
            private val musicBrainzServer = WireMockServer(options().dynamicPort()).apply { start() }
            private val aniListServer = WireMockServer(options().dynamicPort()).apply { start() }

            private val TMDB_MOVIE_SEARCH_JSON =
                """
                {"page":1,"total_results":1,"results":[
                  {"id":550,"title":"파이트 클럽","original_title":"Fight Club",
                   "overview":"모의 TMDB 영화 설명","release_date":"1999-10-15",
                   "original_language":"en","genre_ids":[18]}
                ]}
                """.trimIndent()

            private val TMDB_MULTI_SEARCH_JSON =
                """
                {"page":1,"total_results":2,"results":[
                  {"id":209867,"media_type":"tv","name":"예시 애니메이션",
                   "original_name":"Example Anime","overview":"애니메이션 설명",
                   "first_air_date":"2023-09-29","genre_ids":[16,10759]},
                  {"id":999,"media_type":"person","name":"Ignored Person"}
                ]}
                """.trimIndent()

            private val TMDB_MOVIE_DETAIL_JSON =
                """
                {"id":550,"title":"파이트 클럽","original_title":"Fight Club",
                 "overview":"모의 TMDB 영화 상세","release_date":"1999-10-15",
                 "original_language":"en","status":"Released","runtime":139,
                 "genres":[{"id":18,"name":"드라마"},{"id":53,"name":"스릴러"}]}
                """.trimIndent()

            private fun musicBrainzSearchJson(mbid: String) =
                """
                {"count":1,"release-groups":[
                  {"id":"$mbid","title":"Sample Album","primary-type":"Album",
                   "first-release-date":"2024-05","artist-credit":[{"name":"Example Band"}]}
                ]}
                """.trimIndent()

            private fun musicBrainzDetailJson(mbid: String) =
                """
                {"id":"$mbid","title":"Sample Album","primary-type":"Album",
                 "first-release-date":"2024-05-10","disambiguation":"studio release",
                 "artist-credit":[{"name":"Example Band"}],"tags":[{"name":"indie rock"}]}
                """.trimIndent()

            @JvmStatic
            @AfterAll
            fun stopMocks() {
                tmdbServer.stop()
                musicBrainzServer.stop()
                aniListServer.stop()
            }

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("content.external.tmdb.base-url", tmdbServer::baseUrl)
                registry.add("content.external.tmdb.api-key") { TEST_TMDB_KEY }
                registry.add("content.external.musicbrainz.base-url", musicBrainzServer::baseUrl)
                registry.add("content.external.musicbrainz.min-interval-ms") { 0 }
                registry.add("content.external.anilist.base-url", aniListServer::baseUrl)
            }
        }
    }
