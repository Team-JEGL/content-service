package com.github.teamjegl.content.external

import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.adapter.ExternalHttpClient
import com.github.teamjegl.content.external.adapter.ExternalProviderProperties
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI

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

        assertThrows<IllegalArgumentException> { ExternalHttpClient.validatedUri(URI.create("ftp://example.com")) }
        assertThrows<IllegalArgumentException> {
            ExternalHttpClient.validatedUri(URI.create("https://user:pass@example.com/path"))
        }
        assertThrows<IllegalArgumentException> {
            ExternalHttpClient.validatedUri(URI.create("https://example.com/path#frag"))
        }
    }
}
