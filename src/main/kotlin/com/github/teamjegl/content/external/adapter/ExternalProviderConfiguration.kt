package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.external.application.ExternalProviderSettings
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

@ConfigurationProperties("content.external")
data class ExternalProviderProperties(
    override val nonCommercialOnly: Boolean = true,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    val tmdb: TmdbProperties = TmdbProperties(),
    val musicbrainz: MusicBrainzProperties = MusicBrainzProperties(),
    val anilist: AniListProperties = AniListProperties(),
) : ExternalProviderSettings {
    init {
        require(nonCommercialOnly) { "External providers must remain in non-commercial mode (D-V41-112, Duet-D15)" }
        require(timeoutMs > 0) { "content.external.timeout-ms must be positive" }
        require(maxConcurrent > 0) { "content.external.max-concurrent must be positive" }
        require(maxResponseBytes > 0) { "content.external.max-response-bytes must be positive" }
        require(musicbrainz.minIntervalMs >= 0) { "content.external.musicbrainz.min-interval-ms must be non-negative" }
        require(musicbrainz.userAgent.isNotBlank()) { "content.external.musicbrainz.user-agent must not be blank" }
    }

    override fun isEnabled(provider: ExternalProviderKey): Boolean =
        when (provider) {
            ExternalProviderKey.TMDB -> tmdb.enabled
            ExternalProviderKey.MUSICBRAINZ -> musicbrainz.enabled
            ExternalProviderKey.ANILIST -> anilist.enabled
        }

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
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExternalProviderProperties::class)
class ExternalProviderConfiguration
