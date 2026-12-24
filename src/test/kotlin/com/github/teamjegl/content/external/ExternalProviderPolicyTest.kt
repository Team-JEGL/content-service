package com.github.teamjegl.content.external

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.adapter.ExternalHttpClient
import com.github.teamjegl.content.external.adapter.ExternalProviderProperties
import com.github.teamjegl.content.external.application.ExternalOperation
import com.github.teamjegl.content.external.application.InMemoryExternalRateLimiter
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalImportCommand
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.shared.domain.RateLimited
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class ExternalProviderPolicyTest {
    @Test
    fun `default properties enforce non-commercial mode and default-off anilist`() {
        val defaults = ExternalProviderProperties()
        assertThat(defaults.nonCommercialOnly).isTrue()
        assertThat(defaults.isEnabled(ExternalProviderKey.TMDB)).isTrue()
        assertThat(defaults.isEnabled(ExternalProviderKey.MUSICBRAINZ)).isTrue()
        assertThat(defaults.isEnabled(ExternalProviderKey.ANILIST)).isFalse()
        assertThat(defaults.tmdb.apiKey).isEmpty()
        assertThat(defaults.anilist.accessToken).isEmpty()
    }

    @Test
    fun `commercial mode and invalid settings are rejected`() {
        assertThrows<IllegalArgumentException> { ExternalProviderProperties(nonCommercialOnly = false) }
        assertThrows<IllegalArgumentException> { ExternalProviderProperties(timeoutMs = 0) }
        assertThrows<IllegalArgumentException> { ExternalProviderProperties(maxConcurrent = 0) }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                musicbrainz = ExternalProviderProperties.MusicBrainzProperties(userAgent = "  "),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                musicbrainz = ExternalProviderProperties.MusicBrainzProperties(maxWaitMs = -1),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                rateLimit = ExternalProviderProperties.RateLimitProperties(windowSeconds = 0),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                rateLimit = ExternalProviderProperties.RateLimitProperties(searchMaxRequests = 0),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                rateLimit = ExternalProviderProperties.RateLimitProperties(detailMaxRequests = 0),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                rateLimit = ExternalProviderProperties.RateLimitProperties(importMaxRequests = 0),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                rateLimit = ExternalProviderProperties.RateLimitProperties(maxTrackedBuckets = 0),
            )
        }
        assertThrows<IllegalArgumentException> {
            ExternalProviderProperties(
                tmdb = ExternalProviderProperties.TmdbProperties(baseUrl = "ftp://invalid.example"),
            )
        }
    }

    @Test
    fun `anilist detail model rejects persisted flag`() {
        assertThrows<IllegalArgumentException> {
            ExternalContentDetail(
                provider = ExternalProviderKey.ANILIST,
                externalId = "154587",
                categoryKey = CategoryKey("animation"),
                title = "Anime",
                originalTitle = null,
                description = null,
                releaseDate = null,
                tags = emptyList(),
                attributes = ContentAttributes(emptyMap()),
                persisted = true,
            )
        }
    }

    @Test
    fun `external import domain models enforce public visibility`() {
        assertThat(ExternalImportCommand("movie:550", null).visibility).isEqualTo(Visibility.PUBLIC)
        assertThrows<IllegalArgumentException> {
            ExternalImportCommand("movie:550", null, Visibility.PRIVATE)
        }
        assertThrows<IllegalArgumentException> {
            Content.registerApproved(
                id = newId(),
                draft =
                    ContentDraft(
                        categoryKey = CategoryKey("movie"),
                        title = "Private Import",
                        originalTitle = null,
                        description = null,
                        parentId = null,
                        releaseDate = null,
                        attributes = ContentAttributes(emptyMap()),
                        visibility = Visibility.PRIVATE,
                    ),
                registeredBy = PrincipalRef(PrincipalType.USER, newId()),
                now = Instant.parse("2026-12-24T12:00:00Z"),
            )
        }
    }

    @Test
    fun `provider external id validation and uri safety checks reject malformed input`() {
        assertThat(ExternalProviderKey.TMDB.validExternalId("movie:550")).isTrue()
        assertThat(ExternalProviderKey.TMDB.validExternalId("tv:1399")).isTrue()
        assertThat(ExternalProviderKey.TMDB.validExternalId("person:10")).isFalse()
        assertThat(ExternalProviderKey.MUSICBRAINZ.validExternalId("11111111-2222-3333-4444-555555555555")).isTrue()
        assertThat(ExternalProviderKey.MUSICBRAINZ.validExternalId("../etc")).isFalse()
        assertThat(ExternalProviderKey.ANILIST.validExternalId("154587")).isTrue()
        assertThat(ExternalProviderKey.ANILIST.validExternalId("0")).isFalse()
        assertThat(ExternalProviderKey.storageViolation("spotify")).isEqualTo("EXCLUDED")
        assertThat(ExternalProviderKey.storageViolation("anilist")).isEqualTo("NOT_STORABLE")
        assertThat(ExternalProviderKey.storageViolation("tmdb")).isNull()
        assertThat(ExternalProviderKey.storageViolation("musicbrainz")).isNull()
        assertThat(ExternalProviderKey.manualWriteViolation("spotify")).isEqualTo("EXCLUDED")
        assertThat(ExternalProviderKey.manualWriteViolation("anilist")).isEqualTo("NOT_STORABLE")
        assertThat(ExternalProviderKey.manualWriteViolation("tmdb")).isEqualTo("IMPORT_ONLY")
        assertThat(ExternalProviderKey.manualWriteViolation("musicbrainz")).isEqualTo("IMPORT_ONLY")
        assertThat(ExternalProviderKey.manualWriteViolation("sample")).isNull()

        assertThrows<IllegalArgumentException> { ExternalHttpClient.validatedUri(URI.create("ftp://example.com")) }
        assertThrows<IllegalArgumentException> {
            ExternalHttpClient.validatedUri(URI.create("https://user:pass@example.com/path"))
        }
        assertThrows<IllegalArgumentException> {
            ExternalHttpClient.validatedUri(URI.create("https://example.com/path#frag"))
        }
    }

    @Test
    fun `in-memory rate limiter enforces per-principal limits, resets after window, and bounds buckets`() {
        var now = Instant.parse("2026-12-24T12:00:00Z")
        val clock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant = now
            }
        val settings =
            ExternalProviderProperties(
                rateLimit =
                    ExternalProviderProperties.RateLimitProperties(
                        windowSeconds = 10,
                        searchMaxRequests = 2,
                        detailMaxRequests = 1,
                        importMaxRequests = 1,
                        maxTrackedBuckets = 2,
                    ),
            )
        val limiter = InMemoryExternalRateLimiter(settings, clock)
        val userA = newId()
        val userB = newId()
        val userC = newId()

        limiter.acquire(userA, ExternalProviderKey.TMDB, ExternalOperation.SEARCH)
        now = now.plusSeconds(2)
        limiter.acquire(userA, ExternalProviderKey.TMDB, ExternalOperation.SEARCH)
        val limited =
            assertThrows<RateLimited> {
                limiter.acquire(userA, ExternalProviderKey.TMDB, ExternalOperation.SEARCH)
            }
        assertThat(limited.code).isEqualTo("RATE_LIMITED")
        assertThat(limited.retryAfterSeconds).isEqualTo(8L)

        // Separate user and separate provider remain unaffected.
        limiter.acquire(userB, ExternalProviderKey.TMDB, ExternalOperation.SEARCH)
        limiter.acquire(userC, ExternalProviderKey.MUSICBRAINZ, ExternalOperation.DETAIL)

        // Window elapses for the oldest entry of userA.
        now = now.plusSeconds(8)
        limiter.acquire(userA, ExternalProviderKey.TMDB, ExternalOperation.SEARCH)
    }
}
