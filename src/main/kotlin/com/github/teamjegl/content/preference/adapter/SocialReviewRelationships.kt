package com.github.teamjegl.content.preference.adapter

import com.github.teamjegl.content.preference.application.ReviewRelationship
import com.github.teamjegl.content.preference.application.ReviewRelationships
import com.github.teamjegl.content.shared.domain.isUuid7
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Component
class SocialReviewRelationships(
    @Value("\${content.social.base-url:}") private val baseUrl: String,
    @Value("\${content.social.token-url:}") tokenUrl: String,
    @Value("\${content.social.client-secret:}") clientSecret: String,
    @Value("\${content.social.client-id:svc-content}") clientId: String,
    @Value("\${content.social.budget-ms:500}") private val budgetMs: Long,
) : ReviewRelationships {
    private val tokens = SocialTokens(tokenUrl, clientSecret, clientId)
    private val logger = LoggerFactory.getLogger(javaClass)

    // Bound the entire operation, including lock contention, signing, DNS and response body reads.
    override fun lookup(
        viewerId: UUID,
        authorIds: List<UUID>,
        deadlineNanos: Long?,
    ): Map<UUID, ReviewRelationship> {
        val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val deadline = deadlineNanos?.let { minOf(it, limit) } ?: limit
        val task = FutureTask { fetch(viewerId, authorIds, deadline) }
        Thread.startVirtualThread(task)
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: TimeoutException) {
            logger.debug("Social lookup deadline exceeded")
        } catch (_: ExecutionException) {
            // Exceptions can include credentials or fragments of the response.
            logger.debug("Social lookup failed")
        } finally {
            task.cancel(true)
        }
        return emptyMap()
    }

    private fun fetch(
        viewerId: UUID,
        authors: List<UUID>,
        deadline: Long,
    ): Map<UUID, ReviewRelationship> {
        require(budgetMs > 0 && authors.size in 1..100 && authors.distinct().size == authors.size)
        require(isUuid7(viewerId.toString()) && authors.all { isUuid7(it.toString()) })
        val origin = endpoint(baseUrl)
        require(origin.rawPath.isEmpty() || origin.rawPath == "/")
        val body = mapper.writeValueAsBytes(mapOf("viewerId" to viewerId, "authorIds" to authors))
        val token = tokens.current(deadline)
        val request =
            HttpRequest
                .newBuilder(origin.resolve("/api/v1/internal/relationships/lookup"))
                .header("Authorization", "Bearer ${token.value}")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        val response = send(request, deadline)
        if (response.statusCode() == 401) tokens.reject(token)
        val root = json(response)
        val items = root.required("items")
        require(root.size() == 1 && items.isArray && items.size() == authors.size)
        return authors.indices.associate { index ->
            val item = items.required(index)
            require(item.size() == 3 && item.required("authorId").stringValue() == authors[index].toString())
            val following = item.required("following")
            val blocked = item.required("blocked")
            require(following.isBoolean && blocked.isBoolean)
            authors[index] to ReviewRelationship(following.booleanValue(), blocked.booleanValue())
        }
    }
}

private val mapper =
    JsonMapper
        .builder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()
private val client = HttpClient.newHttpClient()
private const val MAX_RESPONSE_BYTES = 65536L

internal fun endpoint(url: String): URI =
    URI.create(url).apply {
        require(scheme in setOf("http", "https") && host != null && userInfo == null)
        require(query == null && fragment == null)
    }

internal fun send(
    request: HttpRequest.Builder,
    deadline: Long,
): HttpResponse<ByteArray> =
    client.send(
        request.header("Accept", "application/json").timeout(Duration.ofNanos(deadline - System.nanoTime())).build(),
        HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES),
    )

internal fun json(response: HttpResponse<ByteArray>): JsonNode {
    require(response.statusCode() == java.net.HttpURLConnection.HTTP_OK)
    val type =
        response
            .headers()
            .firstValue("Content-Type")
            .orElse("")
            .substringBefore(';')
            .trim()
    require(type.equals("application/json", ignoreCase = true))
    return mapper.readTree(response.body())
}
