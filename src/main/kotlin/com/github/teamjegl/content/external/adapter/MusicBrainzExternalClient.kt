package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.application.ExternalProviderClient
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalContentSummary
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.external.domain.ExternalTextNormalizer
import com.github.teamjegl.content.shared.domain.DependencyUnavailable
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.util.concurrent.TimeUnit

@Component
class MusicBrainzExternalClient(
    private val properties: ExternalProviderProperties,
    private val http: ExternalHttpClient,
) : ExternalProviderClient {
    override val provider: ExternalProviderKey = ExternalProviderKey.MUSICBRAINZ
    private val rateLock = Any()
    private var nextAllowedNanos: Long = 0L

    override fun search(
        query: String,
        categoryKey: CategoryKey?,
        page: PageRequest,
    ): Page<ExternalContentSummary> {
        throttle()
        val uri =
            ExternalHttpClient.buildUri(
                properties.musicbrainz.baseUrl,
                "/release-group",
                mapOf(
                    "query" to query,
                    "fmt" to "json",
                    "limit" to page.size.toString(),
                    "offset" to page.offset.toString(),
                ),
            )
        val root = http.getJson(provider.key, uri, headers())
        val groups = root.path("release-groups")
        val items =
            if (!groups.isArray) {
                emptyList()
            } else {
                groups.mapNotNull(::mapSummary).take(page.size)
            }
        val total = root.path("count").asLong(items.size.toLong()).coerceAtLeast(items.size.toLong())
        return Page(items, page, total)
    }

    override fun fetchDetail(externalId: String): ExternalContentDetail {
        throttle()
        val uri =
            ExternalHttpClient.buildUri(
                properties.musicbrainz.baseUrl,
                "/release-group/$externalId",
                mapOf("fmt" to "json", "inc" to "artists+tags"),
            )
        val root = http.getJson(provider.key, uri, headers())
        val id = root.path("id").textOrNull()?.takeIf(provider::validExternalId) ?: externalId
        val firstRelease = root.path("first-release-date").textOrNull()
        val attributes = buildAttributes(root, firstRelease)
        val tags =
            ExternalTextNormalizer.tags(
                root.path("tags").mapNotNull { it.path("name").textOrNull() },
            )
        return ExternalContentDetail(
            provider = provider,
            externalId = id,
            categoryKey = MUSIC_CATEGORY,
            title = ExternalTextNormalizer.title(root.path("title").textOrNull(), id),
            originalTitle = null,
            description = ExternalTextNormalizer.description(root.path("disambiguation").textOrNull()),
            releaseDate = ExternalTextNormalizer.date(firstRelease),
            tags = tags,
            attributes = ContentAttributes(attributes),
            persisted = false,
        )
    }

    private fun mapSummary(item: JsonNode): ExternalContentSummary? {
        val id = item.path("id").textOrNull()?.takeIf(provider::validExternalId) ?: return null
        val firstRelease = item.path("first-release-date").textOrNull()
        val attributes = buildAttributes(item, firstRelease)
        return ExternalContentSummary(
            provider = provider,
            externalId = id,
            categoryKey = MUSIC_CATEGORY,
            title = ExternalTextNormalizer.title(item.path("title").textOrNull(), id),
            originalTitle = null,
            description = ExternalTextNormalizer.description(item.path("disambiguation").textOrNull()),
            releaseDate = ExternalTextNormalizer.date(firstRelease),
            attributes = ContentAttributes(attributes),
        )
    }

    private fun buildAttributes(
        node: JsonNode,
        firstRelease: String?,
    ): Map<String, Any> {
        val attributes = linkedMapOf<String, Any>()
        ExternalTextNormalizer.attributeText(node.path("primary-type").textOrNull())?.let {
            attributes["primaryType"] = it
        }
        val artist = artistCredit(node.path("artist-credit"))
        ExternalTextNormalizer.attributeText(artist)?.let {
            attributes["artist"] = it
        }
        if (firstRelease != null && ExternalTextNormalizer.date(firstRelease) == null) {
            ExternalTextNormalizer.attributeText(firstRelease)?.let {
                attributes["firstReleaseDate"] = it
            }
        }
        return attributes
    }

    private fun artistCredit(credit: JsonNode): String? {
        if (!credit.isArray || credit.isEmpty) return null
        return buildString {
            credit.forEach { entry ->
                val name = entry.path("name").textOrNull() ?: entry.path("artist").path("name").textOrNull()
                if (name != null) append(name)
                entry.path("joinphrase").textOrNull()?.let(::append)
            }
        }.trim().takeIf { it.isNotEmpty() }
    }

    private fun headers(): Map<String, String> = mapOf("User-Agent" to properties.musicbrainz.userAgent)

    private fun throttle() {
        val intervalMs = properties.musicbrainz.minIntervalMs
        if (intervalMs <= 0L) return
        val intervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs)
        val maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(minOf(properties.musicbrainz.maxWaitMs, properties.timeoutMs))
        val waitNanos =
            synchronized(rateLock) {
                val now = System.nanoTime()
                val scheduled = maxOf(now, nextAllowedNanos)
                val needed = scheduled - now
                if (needed > maxWaitNanos) {
                    val retryAfterSeconds = TimeUnit.NANOSECONDS.toSeconds(needed).coerceAtLeast(1L)
                    throw DependencyUnavailable(retryAfterSeconds = retryAfterSeconds)
                }
                nextAllowedNanos = scheduled + intervalNanos
                needed
            }
        if (waitNanos > 0L) {
            try {
                TimeUnit.NANOSECONDS.sleep(waitNanos)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DependencyUnavailable()
            }
        }
    }

    private companion object {
        val MUSIC_CATEGORY = CategoryKey("music")
    }
}
