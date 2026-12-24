package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.external.application.ExternalProviderSettings
import com.github.teamjegl.content.external.application.ExternalRateLimitSettings
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.net.URI

@ConfigurationProperties("content.external")
data class ExternalProviderProperties(
    override val nonCommercialOnly: Boolean = true,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    val rateLimit: RateLimitProperties = RateLimitProperties(),
    val tmdb: TmdbProperties = TmdbProperties(),
    val musicbrainz: MusicBrainzProperties = MusicBrainzProperties(),
    val anilist: AniListProperties = AniListProperties(),
) : ExternalProviderSettings,
    ExternalRateLimitSettings {
    init {
        require(nonCommercialOnly) { "External providers must remain in non-commercial mode (D-V41-112, Duet-D15)" }
        require(timeoutMs > 0) { "content.external.timeout-ms must be positive" }
        require(maxConcurrent > 0) { "content.external.max-concurrent must be positive" }
        require(maxResponseBytes > 0) { "content.external.max-response-bytes must be positive" }
        require(rateLimit.windowSeconds > 0) { "content.external.rate-limit.window-seconds must be positive" }
        require(rateLimit.searchMaxRequests > 0) { "content.external.rate-limit.search-max-requests must be positive" }
        require(rateLimit.detailMaxRequests > 0) { "content.external.rate-limit.detail-max-requests must be positive" }
        require(rateLimit.importMaxRequests > 0) { "content.external.rate-limit.import-max-requests must be positive" }
        require(rateLimit.maxTrackedBuckets > 0) { "content.external.rate-limit.max-tracked-buckets must be positive" }
        require(musicbrainz.minIntervalMs >= 0) { "content.external.musicbrainz.min-interval-ms must be non-negative" }
        require(musicbrainz.maxWaitMs >= 0) { "content.external.musicbrainz.max-wait-ms must be non-negative" }
        require(musicbrainz.userAgent.isNotBlank()) { "content.external.musicbrainz.user-agent must not be blank" }
        ExternalHttpClient.validatedUri(URI.create(tmdb.baseUrl))
        ExternalHttpClient.validatedUri(URI.create(musicbrainz.baseUrl))
        ExternalHttpClient.validatedUri(URI.create(anilist.baseUrl))
    }

    override val rateLimitWindowSeconds: Long get() = rateLimit.windowSeconds
    override val searchMaxRequests: Int get() = rateLimit.searchMaxRequests
    override val detailMaxRequests: Int get() = rateLimit.detailMaxRequests
    override val importMaxRequests: Int get() = rateLimit.importMaxRequests
    override val maxTrackedBuckets: Int get() = rateLimit.maxTrackedBuckets

    override fun isEnabled(provider: ExternalProviderKey): Boolean =
        when (provider) {
            ExternalProviderKey.TMDB -> tmdb.enabled
            ExternalProviderKey.MUSICBRAINZ -> musicbrainz.enabled
            ExternalProviderKey.ANILIST -> anilist.enabled
        }

    data class RateLimitProperties(
        val windowSeconds: Long = DEFAULT_RATE_LIMIT_WINDOW_SECONDS,
        val searchMaxRequests: Int = DEFAULT_SEARCH_MAX_REQUESTS,
        val detailMaxRequests: Int = DEFAULT_DETAIL_MAX_REQUESTS,
        val importMaxRequests: Int = DEFAULT_IMPORT_MAX_REQUESTS,
        val maxTrackedBuckets: Int = DEFAULT_MAX_TRACKED_BUCKETS,
    )

    data class TmdbProperties(
        val enabled: Boolean = true,
        val baseUrl: String = "https://api.themoviedb.org/3",
        val apiKey: String = "",
        val language: String = "ko-KR",
    )

    data class MusicBrainzProperties(
        val enabled: Boolean = true,
        val baseUrl: String = "https://musicbrainz.org/ws/2",
        val userAgent: String = "kkyal-content-service/0.1.0 (non-commercial)",
        val minIntervalMs: Long = DEFAULT_MUSICBRAINZ_MIN_INTERVAL_MS,
        val maxWaitMs: Long = DEFAULT_MUSICBRAINZ_MAX_WAIT_MS,
    )

    data class AniListProperties(
        val enabled: Boolean = false,
        val baseUrl: String = "https://graphql.anilist.co",
        val accessToken: String = "",
    )

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 2000L
        private const val DEFAULT_MAX_CONCURRENT = 16
        private const val DEFAULT_MAX_RESPONSE_BYTES = 262_144L
        private const val DEFAULT_MUSICBRAINZ_MIN_INTERVAL_MS = 1000L
        private const val DEFAULT_MUSICBRAINZ_MAX_WAIT_MS = 2000L
        private const val DEFAULT_RATE_LIMIT_WINDOW_SECONDS = 60L
        private const val DEFAULT_SEARCH_MAX_REQUESTS = 30
        private const val DEFAULT_DETAIL_MAX_REQUESTS = 60
        private const val DEFAULT_IMPORT_MAX_REQUESTS = 10
        private const val DEFAULT_MAX_TRACKED_BUCKETS = 10_000
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExternalProviderProperties::class)
class ExternalProviderConfiguration
