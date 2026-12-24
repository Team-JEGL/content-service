package com.github.teamjegl.content.external.application

import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.shared.domain.RateLimited
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ExternalOperation {
    SEARCH,
    DETAIL,
    IMPORT,
}

interface ExternalRateLimitSettings {
    val rateLimitWindowSeconds: Long
    val searchMaxRequests: Int
    val detailMaxRequests: Int
    val importMaxRequests: Int
    val maxTrackedBuckets: Int
}

interface ExternalRateLimiter {
    fun acquire(
        principalId: UUID,
        provider: ExternalProviderKey,
        operation: ExternalOperation,
    )
}

/**
 * In-memory per-instance sliding-window rate limiter keyed by (principal, provider, operation).
 * Multi-instance caveats are documented in the external package README.
 */
@Component
class InMemoryExternalRateLimiter(
    private val settings: ExternalRateLimitSettings,
    private val clock: Clock,
) : ExternalRateLimiter {
    private data class BucketKey(
        val principalId: UUID,
        val provider: ExternalProviderKey,
        val operation: ExternalOperation,
    )

    private class Bucket {
        val timestamps = ArrayDeque<Long>()
        var lastSeenMillis: Long = 0L
    }

    private val buckets = ConcurrentHashMap<BucketKey, Bucket>()

    override fun acquire(
        principalId: UUID,
        provider: ExternalProviderKey,
        operation: ExternalOperation,
    ) {
        val limit = limitFor(operation)
        val windowMillis = settings.rateLimitWindowSeconds * MILLIS_PER_SECOND
        val nowMillis = clock.millis()
        val key = BucketKey(principalId, provider, operation)
        if (buckets.size >= settings.maxTrackedBuckets && !buckets.containsKey(key)) {
            evictStale(nowMillis, windowMillis)
        }
        val bucket = buckets.computeIfAbsent(key) { Bucket() }
        synchronized(bucket) {
            prune(bucket, nowMillis, windowMillis)
            bucket.lastSeenMillis = nowMillis
            if (bucket.timestamps.size >= limit) {
                val oldestMillis = bucket.timestamps.first()
                val remainingMillis = (oldestMillis + windowMillis - nowMillis).coerceAtLeast(1L)
                val retryAfterSeconds = (remainingMillis + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND
                throw RateLimited(retryAfterSeconds)
            }
            bucket.timestamps.addLast(nowMillis)
        }
    }

    private fun limitFor(operation: ExternalOperation): Int =
        when (operation) {
            ExternalOperation.SEARCH -> settings.searchMaxRequests
            ExternalOperation.DETAIL -> settings.detailMaxRequests
            ExternalOperation.IMPORT -> settings.importMaxRequests
        }

    private fun prune(
        bucket: Bucket,
        nowMillis: Long,
        windowMillis: Long,
    ) {
        val cutoff = nowMillis - windowMillis
        while (bucket.timestamps.isNotEmpty() && bucket.timestamps.first() <= cutoff) {
            bucket.timestamps.removeFirst()
        }
    }

    private fun evictStale(
        nowMillis: Long,
        windowMillis: Long,
    ) {
        val cutoff = nowMillis - windowMillis
        buckets.entries.removeIf { (_, bucket) ->
            synchronized(bucket) {
                prune(bucket, nowMillis, windowMillis)
                bucket.timestamps.isEmpty() && bucket.lastSeenMillis <= cutoff
            }
        }
        if (buckets.size >= settings.maxTrackedBuckets) {
            val oldest =
                buckets.entries
                    .minByOrNull { (_, bucket) -> synchronized(bucket) { bucket.lastSeenMillis } }
                    ?.key
            if (oldest != null) buckets.remove(oldest)
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000L
    }
}
