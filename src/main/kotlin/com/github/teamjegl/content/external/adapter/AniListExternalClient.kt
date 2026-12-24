package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.application.ExternalProviderClient
import com.github.teamjegl.content.external.application.ExternalProviderService
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalContentSummary
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.external.domain.ExternalTextNormalizer
import com.github.teamjegl.content.shared.domain.DependencyUnavailable
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.Unprocessable
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate

/**
 * D-V41-112 / Duet-D18: AniList is detail-only and never persisted; feature flag defaults to OFF.
 */
@Component
class AniListExternalClient(
    private val properties: ExternalProviderProperties,
    private val http: ExternalHttpClient,
) : ExternalProviderClient {
    override val provider: ExternalProviderKey = ExternalProviderKey.ANILIST

    override fun search(
        query: String,
        categoryKey: CategoryKey?,
        page: PageRequest,
    ): Page<ExternalContentSummary> = throw Unprocessable(ExternalProviderService.PROVIDER_DETAIL_ONLY)

    override fun fetchDetail(externalId: String): ExternalContentDetail {
        val mediaId = externalId.toIntOrNull() ?: throw ResourceNotFound(ExternalProviderService.EXTERNAL_NOT_FOUND)
        val uri = ExternalHttpClient.validatedUri(URI.create(properties.anilist.baseUrl))
        val headers =
            properties.anilist.accessToken
                .takeIf { it.isNotBlank() }
                ?.let { mapOf("Authorization" to "Bearer $it") }
                .orEmpty()
        val response =
            http.postJson(
                provider.key,
                uri,
                mapOf(
                    "query" to DETAIL_QUERY,
                    "variables" to mapOf("id" to mediaId),
                ),
                headers,
            )
        val media = response.path("data").path("Media")
        if (media.isMissingNode || media.isNull) {
            if (response.path("errors").isArray && !response.path("errors").isEmpty) {
                val notFound = response.path("errors").any { it.path("status").asInt(0) == NOT_FOUND_STATUS }
                if (notFound) throw ResourceNotFound(ExternalProviderService.EXTERNAL_NOT_FOUND)
                throw DependencyUnavailable()
            }
            throw ResourceNotFound(ExternalProviderService.EXTERNAL_NOT_FOUND)
        }
        return mapDetail(media, externalId)
    }

    private fun mapDetail(
        media: JsonNode,
        fallbackId: String,
    ): ExternalContentDetail {
        val resolvedId =
            media
                .path("id")
                .asInt(0)
                .takeIf { it > 0 }
                ?.toString() ?: fallbackId
        val titleNode = media.path("title")
        val title =
            ExternalTextNormalizer.title(
                titleNode.path("english").textOrNull()
                    ?: titleNode.path("romaji").textOrNull()
                    ?: titleNode.path("native").textOrNull(),
                resolvedId,
            )
        val originalTitle = ExternalTextNormalizer.optionalTitle(titleNode.path("native").textOrNull())
        val tags =
            ExternalTextNormalizer.tags(
                media.path("genres").mapNotNull(JsonNode::textOrNull),
            )
        return ExternalContentDetail(
            provider = provider,
            externalId = resolvedId,
            categoryKey = ANIMATION_CATEGORY,
            title = title,
            originalTitle = originalTitle,
            description = ExternalTextNormalizer.description(media.path("description").textOrNull()),
            releaseDate = parseFuzzyDate(media.path("startDate")),
            tags = tags,
            attributes = ContentAttributes(buildAttributes(media)),
            persisted = false,
        )
    }

    private fun buildAttributes(media: JsonNode): Map<String, Any> {
        val attributes = linkedMapOf<String, Any>()
        val episodes = media.path("episodes").asInt(0)
        if (episodes > 0) attributes["episodes"] = BigDecimal.valueOf(episodes.toLong())
        val seasonYear = media.path("seasonYear").asInt(0)
        if (seasonYear > 0) attributes["seasonYear"] = BigDecimal.valueOf(seasonYear.toLong())
        ExternalTextNormalizer.attributeText(media.path("format").textOrNull())?.let { attributes["format"] = it }
        ExternalTextNormalizer.attributeText(media.path("status").textOrNull())?.let { attributes["status"] = it }
        return attributes
    }

    private fun parseFuzzyDate(node: JsonNode): LocalDate? {
        val year = node.path("year").asInt(0)
        val month = node.path("month").asInt(0)
        val day = node.path("day").asInt(0)
        if (year <= 0 || month <= 0 || day <= 0) return null
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    private companion object {
        val ANIMATION_CATEGORY = CategoryKey("animation")
        const val NOT_FOUND_STATUS = 404
        const val DETAIL_QUERY =
            "query (\$id: Int!) { Media(id: \$id, type: ANIME) { " +
                "id title { native romaji english } description(asHtml: false) " +
                "episodes format status seasonYear startDate { year month day } genres } }"
    }
}
