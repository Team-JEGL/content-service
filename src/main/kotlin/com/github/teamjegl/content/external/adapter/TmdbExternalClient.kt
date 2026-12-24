package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.application.ExternalProviderClient
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalContentSummary
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.external.domain.ExternalTextNormalizer
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

@Component
class TmdbExternalClient(
    private val properties: ExternalProviderProperties,
    private val http: ExternalHttpClient,
) : ExternalProviderClient {
    override val provider: ExternalProviderKey = ExternalProviderKey.TMDB

    override fun search(
        query: String,
        categoryKey: CategoryKey?,
        page: PageRequest,
    ): Page<ExternalContentSummary> {
        val searchPath =
            when (categoryKey?.value) {
                "movie" -> "/search/movie"
                "series" -> "/search/tv"
                else -> "/search/multi"
            }
        val uri =
            ExternalHttpClient.buildUri(
                properties.tmdb.baseUrl,
                searchPath,
                mapOf(
                    "query" to query,
                    "page" to (page.number + 1).toString(),
                    "language" to properties.tmdb.language,
                    "include_adult" to "false",
                ),
            )
        val root = http.getJson(provider.key, uri, authHeaders())
        val rawResults = root.path("results")
        val items =
            if (!rawResults.isArray) {
                emptyList()
            } else {
                rawResults
                    .mapNotNull { item -> mapSummary(item, categoryKey) }
                    .take(page.size)
            }
        val total =
            if (categoryKey?.value == "animation") {
                items.size.toLong()
            } else {
                root.path("total_results").asLong(items.size.toLong()).coerceAtLeast(items.size.toLong())
            }
        return Page(items, page, total)
    }

    override fun fetchDetail(externalId: String): ExternalContentDetail {
        val separator = externalId.indexOf(':')
        val mediaType = externalId.substring(0, separator)
        val numericId = externalId.substring(separator + 1)
        val uri =
            ExternalHttpClient.buildUri(
                properties.tmdb.baseUrl,
                "/$mediaType/$numericId",
                mapOf("language" to properties.tmdb.language),
            )
        val root = http.getJson(provider.key, uri, authHeaders())
        val genreIds = root.path("genres").mapNotNull { it.path("id").asInt(-1).takeIf { id -> id > 0 } }
        val tags =
            ExternalTextNormalizer.tags(
                root.path("genres").mapNotNull { it.path("name").textOrNull() },
            )
        val isMovie = mediaType == "movie"
        val title =
            ExternalTextNormalizer.title(
                root.path(if (isMovie) "title" else "name").textOrNull(),
                externalId,
            )
        val originalTitle =
            ExternalTextNormalizer.optionalTitle(
                root.path(if (isMovie) "original_title" else "original_name").textOrNull(),
            )
        val releaseDate =
            ExternalTextNormalizer.date(
                root.path(if (isMovie) "release_date" else "first_air_date").textOrNull(),
            )
        val attributes = buildDetailAttributes(root, mediaType)
        return ExternalContentDetail(
            provider = provider,
            externalId = "$mediaType:$numericId",
            categoryKey = resolveCategory(mediaType, genreIds),
            title = title,
            originalTitle = originalTitle,
            description = ExternalTextNormalizer.description(root.path("overview").textOrNull()),
            releaseDate = releaseDate,
            tags = tags,
            attributes = ContentAttributes(attributes),
            persisted = false,
        )
    }

    private fun mapSummary(
        item: JsonNode,
        requestedCategory: CategoryKey?,
    ): ExternalContentSummary? {
        val mediaType = resolveMediaType(item, requestedCategory)
        val id = item.path("id").asLong(-1L)
        val genreIds = item.path("genre_ids").mapNotNull { it.asInt(-1).takeIf { g -> g > 0 } }
        val resolvedCategory = mediaType?.let { resolveCategory(it, genreIds) }
        val matchesCategory =
            resolvedCategory != null &&
                (requestedCategory?.value != "animation" || resolvedCategory.value == "animation")
        return if (mediaType != null && id > 0L && matchesCategory) {
            buildSummary(item, mediaType, id, checkNotNull(resolvedCategory))
        } else {
            null
        }
    }

    private fun resolveMediaType(
        item: JsonNode,
        requestedCategory: CategoryKey?,
    ): String? {
        val candidate =
            item.path("media_type").textOrNull()
                ?: when (requestedCategory?.value) {
                    "movie" -> "movie"
                    "series" -> "tv"
                    else -> null
                }
        return candidate?.takeIf { it == "movie" || it == "tv" }
    }

    private fun buildSummary(
        item: JsonNode,
        mediaType: String,
        id: Long,
        resolvedCategory: CategoryKey,
    ): ExternalContentSummary {
        val isMovie = mediaType == "movie"
        val externalId = "$mediaType:$id"
        val attributes = linkedMapOf<String, Any>("mediaType" to mediaType)
        ExternalTextNormalizer.attributeText(item.path("original_language").textOrNull())?.let {
            attributes["originalLanguage"] = it
        }
        return ExternalContentSummary(
            provider = provider,
            externalId = externalId,
            categoryKey = resolvedCategory,
            title = ExternalTextNormalizer.title(item.path(if (isMovie) "title" else "name").textOrNull(), externalId),
            originalTitle =
                ExternalTextNormalizer.optionalTitle(
                    item.path(if (isMovie) "original_title" else "original_name").textOrNull(),
                ),
            description = ExternalTextNormalizer.description(item.path("overview").textOrNull()),
            releaseDate =
                ExternalTextNormalizer.date(
                    item.path(if (isMovie) "release_date" else "first_air_date").textOrNull(),
                ),
            attributes = ContentAttributes(attributes),
        )
    }

    private fun buildDetailAttributes(
        root: JsonNode,
        mediaType: String,
    ): Map<String, Any> {
        val attributes = linkedMapOf<String, Any>("mediaType" to mediaType)
        ExternalTextNormalizer.attributeText(root.path("original_language").textOrNull())?.let {
            attributes["originalLanguage"] = it
        }
        ExternalTextNormalizer.attributeText(root.path("status").textOrNull())?.let {
            attributes["status"] = it
        }
        val runtime = root.path("runtime").asInt(0)
        if (runtime > 0) attributes["runtimeMinutes"] = BigDecimal.valueOf(runtime.toLong())
        val episodes = root.path("number_of_episodes").asInt(0)
        if (episodes > 0) attributes["episodeCount"] = BigDecimal.valueOf(episodes.toLong())
        return attributes
    }

    private fun resolveCategory(
        mediaType: String,
        genreIds: List<Int>,
    ): CategoryKey =
        when {
            ANIMATION_GENRE_ID in genreIds -> CategoryKey("animation")
            mediaType == "tv" -> CategoryKey("series")
            else -> CategoryKey("movie")
        }

    private fun authHeaders(): Map<String, String> =
        properties.tmdb.apiKey
            .takeIf { it.isNotBlank() }
            ?.let { mapOf("Authorization" to "Bearer $it") }
            .orEmpty()

    private companion object {
        const val ANIMATION_GENRE_ID = 16
    }
}

internal fun JsonNode.textOrNull(): String? = if (isString) stringValue() else null
