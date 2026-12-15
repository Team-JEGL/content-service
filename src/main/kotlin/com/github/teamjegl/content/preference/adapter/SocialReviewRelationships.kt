package com.github.teamjegl.content.preference.adapter

import com.github.teamjegl.content.preference.application.ReviewRelationship
import com.github.teamjegl.content.preference.application.ReviewRelationships
import com.github.teamjegl.content.shared.domain.isUuid7
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Configuration(proxyBeanMethods = false)
internal class SocialMetrics {
    @Bean
    @ConditionalOnMissingBean(MeterRegistry::class)
    fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
}

@Component
class SocialReviewRelationships(
    @Value("\${content.social.base-url:}") private val baseUrl: String,
    @Value("\${content.social.token-url:}") tokenUrl: String,
    @Value("\${content.social.client-secret:}") clientSecret: String,
    @Value("\${content.social.client-id:svc-content}") clientId: String,
    @Value("\${content.social.budget-ms:500}") private val budgetMs: Long,
    @Value("\${content.social.max-concurrent:32}") maxConcurrent: Int,
    clock: Clock,
    registry: MeterRegistry,
) : ReviewRelationships {
    private val permitTimeouts = registry.counter("content.social.lookup.permit.timeouts")
    private val permits = Semaphore(maxConcurrent)
    private val tokens = SocialTokens(tokenUrl, clientSecret, clientId, clock)
    private val logger = LoggerFactory.getLogger(javaClass)

    // Bound the entire operation, including lock contention, signing, DNS and response body reads.
    override fun lookup(
        viewerId: UUID,
        authorIds: List<UUID>,
        deadlineNanos: Long?,
    ): Map<UUID, ReviewRelationship> {
        val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val deadline = deadlineNanos?.let { minOf(it, limit) } ?: limit
        val progress = Progress()
        try {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw TimeoutException()
            if (!permits.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
                permitTimeouts.increment()
                throw TimeoutException()
            }
            return runWithPermit(deadline) { fetch(viewerId, authorIds, deadline, progress) }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            logFailure(progress.stage, failure)
        } catch (failure: TimeoutException) {
            logFailure(progress.stage, failure)
        } catch (failure: ExecutionException) {
            logFailure(progress.stage, failure.cause ?: failure)
        }
        return emptyMap()
    }

    private fun <T> runWithPermit(
        deadline: Long,
        operation: () -> T,
    ): T {
        val task =
            FutureTask {
                if (deadline - System.nanoTime() <= 0) throw TimeoutException()
                operation()
            }
        var started = false
        try {
            Thread.startVirtualThread {
                // Even a task cancelled before run() must release, but only after I/O stops.
                try {
                    task.run()
                } finally {
                    permits.release()
                }
            }
            started = true
            val result = task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
            if (Thread.interrupted()) throw InterruptedException()
            if (deadline - System.nanoTime() <= 0) throw TimeoutException()
            return result
        } finally {
            if (!started) permits.release()
            task.cancel(true)
        }
    }

    private class Progress {
        @Volatile
        var stage = "lookup"
    }

    private fun logFailure(
        stage: String,
        failure: Throwable,
    ) {
        // Exception messages and stack traces can contain credentials or response bodies.
        val reason = if (failure is SocialHttpException) "HTTP ${failure.status}" else failure.javaClass.simpleName
        logger.warn("Social lookup failed stage={} with {}", stage, reason)
    }

    private fun fetch(
        viewerId: UUID,
        authors: List<UUID>,
        deadline: Long,
        progress: Progress,
    ): Map<UUID, ReviewRelationship> {
        require(budgetMs > 0 && authors.size in 1..100 && authors.distinct().size == authors.size)
        require(isUuid7(viewerId.toString()) && authors.all { isUuid7(it.toString()) })
        val origin = endpoint(baseUrl)
        require(origin.rawPath.isEmpty() || origin.rawPath == "/")
        val body = mapper.writeValueAsBytes(mapOf("viewerId" to viewerId, "authorIds" to authors))
        progress.stage = "token"
        val token = tokens.current(deadline)
        progress.stage = "lookup"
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

private class SocialHttpException(
    val status: Int,
) : RuntimeException()

internal fun json(response: HttpResponse<ByteArray>): JsonNode {
    if (response.statusCode() != java.net.HttpURLConnection.HTTP_OK) throw SocialHttpException(response.statusCode())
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
