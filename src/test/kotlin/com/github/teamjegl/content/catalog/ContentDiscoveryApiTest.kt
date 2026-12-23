package com.github.teamjegl.content.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContentDiscoveryApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val owner = MockIssuer.user(RW)
        private val other = MockIssuer.user(RW)
        private val reviewer = MockIssuer.user("$RW content.review:manage", mfa = true)

        @Test
        fun `children check parent access and validate paging`() {
            val parent = created("""{"categoryKey":"movie","title":"hidden parent"}""")
            val path = "/api/v1/contents/$parent/children"
            assertThat(call("GET", path, null).statusCode()).isEqualTo(401)
            assertThat(call("GET", path, MockIssuer.user("content.catalog:write")).statusCode()).isEqualTo(403)
            for (id in listOf(parent, newId().toString())) {
                val response = call("GET", "/api/v1/contents/$id/children", other)
                assertThat(response.statusCode()).isEqualTo(404)
                assertThat(json.readTree(response.body()).path("code").asText()).isEqualTo("CONTENT_NOT_FOUND")
            }
            val empty = json.readTree(call("GET", path, owner).body())
            assertThat(empty.path("items").isArray).isTrue()
            assertThat(empty.at("/page/totalElements").asLong(-1)).isZero()
            for (query in listOf("page=-1", "size=0", "size=101", "page=x")) {
                assertThat(call("GET", "$path?$query", owner).statusCode()).isEqualTo(400)
            }
            assertThat(call("GET", "/api/v1/contents/bad/children", owner).statusCode()).isEqualTo(404)
        }

        @Test
        fun `children filter before paging and count only direct visible items`() {
            val parent = created("""{"categoryKey":"movie","title":"parent"}""")

            fun child(
                title: String,
                visibility: String = "PUBLIC",
            ) = created("""{"categoryKey":"movie","title":"$title","parentId":"$parent","visibility":"$visibility"}""")
            val first = child("first")
            val hidden = child("secret", "PRIVATE")
            val last = child("last")
            val pending = child("pending")
            val rejected = child("rejected")
            val grandchild = created("""{"categoryKey":"movie","title":"grandchild","parentId":"$first"}""")
            for (id in listOf(parent, first, hidden, last, grandchild)) {
                assertThat(review(id, "APPROVE").statusCode()).isEqualTo(200)
            }
            assertThat(review(rejected, "REJECT").statusCode()).isEqualTo(200)
            val path = "/api/v1/contents/$parent/children"
            for ((page, expected) in listOf(listOf(last), listOf(first), emptyList()).withIndex()) {
                val response = call("GET", "$path?size=1&page=$page", other)
                assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
                assertThat(OpenApiContract.violations("ContentPage", response.body())).isEmpty()
                assertThat(response.body()).doesNotContain(hidden, pending, rejected, "secret")
                val body = json.readTree(response.body())
                assertThat(body.at("/page/totalElements").asLong()).isEqualTo(2)
                assertThat(body.path("items").map { it.path("contentId").asText() }).isEqualTo(expected)
            }
            for (token in listOf(owner, reviewer)) {
                val body = json.readTree(call("GET", path, token).body())
                assertThat(body.at("/page/totalElements").asLong()).isEqualTo(5)
                assertThat(body.path("items").map { it.path("contentId").asText() })
                    .containsExactly(rejected, pending, last, hidden, first)
            }
        }

        @Test
        fun `parent ownership grants no extra child access and ties sort by id`() {
            val parent = created("""{"categoryKey":"movie","title":"parent"}""")
            assertThat(review(parent, "APPROVE").statusCode()).isEqualTo(200)
            val draft = """{"categoryKey":"movie","title":"child","parentId":"$parent"}"""
            val own = listOf(created(draft), created(draft)).sorted()
            val foreign = register(draft, token = other)
            assertThat(foreign.statusCode()).isEqualTo(201)
            db
                .sql("UPDATE content SET created_at = '2020-01-01' WHERE parent_id = CAST(? AS uuid)")
                .param(parent)
                .update()
            val path = "/api/v1/contents/$parent/children"
            for ((page, id) in own.withIndex()) {
                val body = json.readTree(call("GET", "$path?size=1&page=$page", owner).body())
                assertThat(body.at("/page/totalElements").asLong()).isEqualTo(2)
                assertThat(body.at("/items/0/contentId").asText()).isEqualTo(id)
            }
            val body = json.readTree(call("GET", path, other).body())
            assertThat(body.at("/page/totalElements").asLong()).isEqualTo(1)
            assertThat(body.at("/items/0/contentId")).isEqualTo(json.readTree(foreign.body()).path("contentId"))
        }

        @Test
        fun `search counts only matching visible content and hides an invisible parent`() {
            val tag = "fixture-${newId()}"
            val subcategory = "sub-${newId()}"
            db
                .sql(
                    """
                    INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                    VALUES (:id, :key, 'movie', '{"en-US":"Child category"}', true, now(), now())
                    """.trimIndent(),
                ).param("id", newId())
                .param("key", subcategory)
                .update()
            val parent = created("""{"categoryKey":"movie","title":"hidden parent","tags":["$tag"]}""")
            val child =
                created(
                    """
                    {"categoryKey":"$subcategory","title":"public child","originalTitle":"Match",
                     "tags":["$tag"],"parentId":"$parent"}
                    """.trimIndent(),
                )
            val privateId =
                created(
                    """{"categoryKey":"movie","title":"Match","tags":["$tag"],"visibility":"PRIVATE"}""",
                )
            assertThat(review(child, "APPROVE").statusCode()).isEqualTo(200)
            assertThat(review(privateId, "APPROVE").statusCode()).isEqualTo(200)
            val path = "/api/v1/contents?tag=$tag&categoryKey=movie"

            val response = call("GET", "$path&query=match&size=1&sort=title,asc", other)
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ContentPage", response.body())).isEmpty()
            val body = json.readTree(response.body())
            assertThat(body.at("/items/0/contentId").asText()).isEqualTo(child)
            assertThat(body.at("/items/0/parentId").isNull).isTrue()
            assertThat(body.at("/page/totalElements").asLong()).isEqualTo(1)
            val relevance = json.readTree(call("GET", "$path&query=atc", other).body())
            assertThat(relevance.at("/items/0/contentId").asText()).isEqualTo(child)
            val guessed = json.readTree(call("GET", "$path&parentId=$parent", other).body())
            assertThat(guessed.at("/page/totalElements").asLong()).isZero()
            val beyond = json.readTree(call("GET", "$path&page=1&size=1", other).body())
            assertThat(beyond.path("items").isEmpty).isTrue()
            assertThat(beyond.at("/page/totalElements").asLong()).isEqualTo(1)
            val own = json.readTree(call("GET", "$path&mine=true", owner).body())
            assertThat(own.path("items").map { it.path("contentId").asText() }).containsExactlyInAnyOrder(
                child,
                parent,
                privateId,
            )
            val reviewerSearch = json.readTree(call("GET", path, reviewer).body())
            assertThat(reviewerSearch.at("/page/totalElements").asLong()).isEqualTo(1)
        }

        @Test
        fun `tags are replaced and the original registration can be replayed`() {
            val key = newId().toString()
            val request = """{"categoryKey":"movie","title":"tag test","tags":["드라마","Drama"]}"""
            val registered = register(request, key = key)
            assertThat(registered.statusCode()).describedAs(registered.body()).isEqualTo(201)
            val body = json.readTree(registered.body())
            val id = body.path("contentId").asText()
            assertThat(body.path("tags").map { it.asText() }).containsExactly("드라마", "Drama")
            val cleared = patch(id, """{"tags":[]}""")
            assertThat(cleared.statusCode()).isEqualTo(200)
            assertThat(json.readTree(cleared.body()).path("tags").isEmpty).isTrue()
            assertThat(events(id).last().at("/data/changedFields/0").asText()).isEqualTo("tags")
            assertThat(json.readTree(register(request, key = key).body())).isEqualTo(body)
        }

        @Test
        fun `patch preserves a hidden parent in storage and masks it even on a no-op`() {
            val parent = created("""{"categoryKey":"movie","title":"parent"}""")
            assertThat(review(parent, "APPROVE").statusCode()).isEqualTo(200)
            val response =
                register(
                    """{"categoryKey":"movie","title":"child","parentId":"$parent"}""",
                    token = other,
                )
            assertThat(response.statusCode()).isEqualTo(201)
            val id = json.readTree(response.body()).path("contentId").asText()
            assertThat(patch(parent, """{"visibility":"PRIVATE"}""").statusCode()).isEqualTo(200)
            for (title in listOf("child", "updated child")) {
                val patched = patch(id, """{"title":"$title"}""", token = other)
                assertThat(patched.statusCode()).isEqualTo(200)
                assertThat(json.readTree(patched.body()).path("parentId").isNull).isTrue()
                val detail = call("GET", "/api/v1/contents/$id", other)
                assertThat(json.readTree(patched.body())).isEqualTo(json.readTree(detail.body()))
            }
            assertThat(storedParent(id)).isEqualTo(parent)
            assertThat(events(id).last().at("/data/parentId").asText()).isEqualTo(parent)
            assertThat(patch(parent, """{"visibility":"PUBLIC"}""").statusCode()).isEqualTo(200)
            val visible = call("GET", "/api/v1/contents/$id", other)
            assertThat(json.readTree(visible.body()).path("parentId").asText()).isEqualTo(parent)
        }

        @Test
        fun `registration replay masks a parent hidden after registration like detail does`() {
            val parent = created("""{"categoryKey":"movie","title":"parent"}""")
            assertThat(review(parent, "APPROVE").statusCode()).isEqualTo(200)
            val request = """{"categoryKey":"movie","title":"child","parentId":"$parent"}"""
            val key = newId().toString()
            val first = register(request, token = other, key = key)
            assertThat(first.statusCode()).isEqualTo(201)
            val id = json.readTree(first.body()).path("contentId").asText()
            assertThat(json.readTree(first.body()).path("parentId").asText()).isEqualTo(parent)

            assertThat(patch(parent, """{"visibility":"PRIVATE"}""").statusCode()).isEqualTo(200)
            val replayed = register(request, token = other, key = key)
            assertThat(replayed.statusCode()).isEqualTo(201)
            assertThat(OpenApiContract.violations("Content", replayed.body())).isEmpty()
            val detail = call("GET", "/api/v1/contents/$id", other)
            assertThat(json.readTree(replayed.body())).isEqualTo(json.readTree(detail.body()))
            assertThat(json.readTree(replayed.body()).path("parentId").isNull).isTrue()
            assertThat(storedParent(id)).isEqualTo(parent)
            assertThat(events(id).single().at("/data/parentId").asText()).isEqualTo(parent)

            assertThat(patch(parent, """{"visibility":"PUBLIC"}""").statusCode()).isEqualTo(200)
            val visible = register(request, token = other, key = key)
            assertThat(json.readTree(visible.body())).isEqualTo(json.readTree(first.body()))
        }

        @Test
        fun `external lookup matches detail visibility and masks a hidden parent`() {
            val parent = created("""{"categoryKey":"movie","title":"hidden parent"}""")
            val externalId = newId()
            val path = externalLookup(externalId.toString())
            val id =
                created(
                    """{"categoryKey":"movie","title":"child","parentId":"$parent",
                    "externalIds":[{"provider":"sample","id":"$externalId"}]}""",
                )
            val hidden = call("GET", path, other)
            val missing = call("GET", externalLookup(newId().toString()), other)
            assertThat(hidden.statusCode()).isEqualTo(404)
            assertThat(missing.statusCode()).isEqualTo(404)
            assertThat(json.readTree(hidden.body()).path("code").asText()).isEqualTo("CONTENT_NOT_FOUND")
            assertThat(json.readTree(hidden.body()).path("code")).isEqualTo(json.readTree(missing.body()).path("code"))
            assertThat(call("GET", path, owner).statusCode()).isEqualTo(200)
            assertThat(call("GET", path, reviewer).statusCode()).isEqualTo(200)
            assertThat(call("GET", path, null).statusCode()).isEqualTo(401)
            assertThat(call("GET", path, MockIssuer.user("content.catalog:write")).statusCode()).isEqualTo(403)
            assertThat(call("GET", externalLookup(externalId.toString(), "A"), other).statusCode()).isEqualTo(400)
            assertThat(review(id, "APPROVE").statusCode()).isEqualTo(200)
            val visible = call("GET", path, other)
            assertThat(visible.statusCode()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", visible.body())).isEmpty()
            val detail = call("GET", "/api/v1/contents/$id", other)
            assertThat(json.readTree(visible.body())).isEqualTo(json.readTree(detail.body()))
            assertThat(json.readTree(visible.body()).path("parentId").isNull).isTrue()
            assertThat(patch(id, """{"visibility":"PRIVATE"}""").statusCode()).isEqualTo(200)
            assertThat(call("GET", path, other).statusCode()).isEqualTo(404)
        }

        @Test
        fun `external identifier replacements are atomic and registration snapshots retain original ids`() {
            val first = newId()
            val second = newId()
            val firstValue = """{"provider":"sample","id":"$first"}"""
            val secondValue = """{"provider":"sample","id":"$second"}"""
            val key = newId().toString()
            val request = """{"categoryKey":"movie","title":"first","externalIds":[$firstValue]}"""
            val registration = register(request, key = key)
            assertThat(registration.statusCode()).describedAs(registration.body()).isEqualTo(201)
            val original = json.readTree(registration.body())
            val id = original.path("contentId").asText()
            val duplicate = register(request, token = other)
            assertThat(duplicate.statusCode()).isEqualTo(409)
            assertThat(duplicate.body()).contains("CONTENT_EXTERNAL_ID_EXISTS")
            val otherId = created("""{"categoryKey":"movie","title":"second","externalIds":[$secondValue]}""")
            val rejected = patch(id, """{"title":"changed","externalIds":[$secondValue]}""")
            assertThat(rejected.statusCode()).isEqualTo(409)
            assertThat(rejected.body()).contains("CONTENT_EXTERNAL_ID_EXISTS")
            assertThat(events(id)).hasSize(1)
            val firstPath = externalLookup(first.toString())
            assertThat(json.readTree(call("GET", firstPath, owner).body())).isEqualTo(original)
            assertThat(patch(otherId, """{"externalIds":[]}""").statusCode()).isEqualTo(200)
            val replacement = patch(id, """{"externalIds":[$secondValue]}""")
            assertThat(replacement.statusCode()).isEqualTo(200)
            assertThat(replacement.headers().firstValue("ETag")).hasValue("\"2\"")
            assertThat(events(id).last().at("/data/changedFields/0").asText()).isEqualTo("externalIds")
            assertThat(call("GET", firstPath, owner).statusCode()).isEqualTo(404)
            assertThat(call("GET", externalLookup(second.toString()), owner).statusCode()).isEqualTo(200)
            assertThat(json.readTree(register(request, key = key).body())).isEqualTo(original)
        }

        @Test
        fun `external lookup decodes query values exactly once over HTTP`() {
            val id =
                created(
                    """{"categoryKey":"movie","title":"opaque IDs","externalIds":[
                       {"provider":"sample","id":"catalog/42"},{"provider":"sample","id":"100%"},
                       {"provider":"sample","id":"한글+&="}]}""",
                )
            val literal =
                created(
                    """{"categoryKey":"movie","title":"literal percent",
                       "externalIds":[{"provider":"sample","id":"catalog%2F42"}]}""",
                )
            val encodedIds =
                mapOf(
                    "catalog%2F42" to id,
                    "catalog/42" to id,
                    "100%25" to id,
                    "catalog%252F42" to literal,
                    "%ED%95%9C%EA%B8%80%2B%26%3D" to id,
                )
            for ((encoded, expected) in encodedIds) {
                val response = call("GET", externalLookup(encoded), owner)
                assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
                assertThat(json.readTree(response.body()).path("contentId").asText()).isEqualTo(expected)
            }
            val wrongValue = call("GET", externalLookup("100%2525"), owner)
            assertThat(wrongValue.statusCode()).isEqualTo(404)
            assertThat(call("GET", "/api/v1/external-content-ids/sample/catalog", owner).statusCode()).isEqualTo(403)
            for (query in listOf("provider=sample", "externalId=catalog%2F42", "provider=sample&externalId=")) {
                assertThat(call("GET", "/api/v1/external-content-ids?$query", owner).statusCode()).isEqualTo(400)
            }
            val repeated =
                mapOf(
                    "provider=sample&provider=sample&externalId=catalog%2F42" to "#/query/provider",
                    "provider=sample&externalId=catalog&externalId=42" to "#/query/externalId",
                )
            for ((query, pointer) in repeated) {
                val response = call("GET", "/api/v1/external-content-ids?$query", owner)
                assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(400)
                val errors = json.readTree(response.body()).path("errors")
                assertThat(errors.map { it.path("pointer").asText() to it.path("code").asText() })
                    .containsExactly(pointer to "DUPLICATE")
            }
        }

        private fun externalLookup(
            encodedId: String,
            provider: String = "sample",
        ) = "/api/v1/external-content-ids?provider=$provider&externalId=$encodedId"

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

        private fun events(id: String): List<JsonNode> =
            db
                .sql("SELECT payload FROM outbox_event WHERE partition_key = ? ORDER BY sequence_number")
                .param(id)
                .query(String::class.java)
                .list()
                .map(json::readTree)

        private fun storedParent(id: String): String? =
            db
                .sql("SELECT CAST(parent_id AS text) FROM content WHERE id = CAST(? AS uuid)")
                .param(id)
                .query(String::class.java)
                .optional()
                .orElse(null)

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

        companion object {
            private const val RW = "content.catalog:read content.catalog:write"
            private const val MERGE_PATCH = "application/merge-patch+json"
            private const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
