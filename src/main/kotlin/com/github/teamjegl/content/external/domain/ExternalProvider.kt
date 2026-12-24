package com.github.teamjegl.content.external.domain

import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.catalog.domain.ContentTag
import com.github.teamjegl.content.catalog.domain.ContentText
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import java.time.LocalDate

/** D-V41-112 / Duet-D18: TMDB and MusicBrainz persist to catalog; AniList is detail-only and never stored. */
enum class ExternalProviderUsageMode {
    CATALOG_PERSIST,
    DETAIL_ONLY_NO_STORE,
}

enum class ExternalProviderKey(
    val key: String,
    val usageMode: ExternalProviderUsageMode,
    val supportedCategories: List<CategoryKey>,
    private val idPattern: Regex,
) {
    TMDB(
        key = "tmdb",
        usageMode = ExternalProviderUsageMode.CATALOG_PERSIST,
        supportedCategories = listOf(CategoryKey("movie"), CategoryKey("series"), CategoryKey("animation")),
        idPattern = Regex("^(movie|tv):[1-9][0-9]{0,11}$"),
    ),
    MUSICBRAINZ(
        key = "musicbrainz",
        usageMode = ExternalProviderUsageMode.CATALOG_PERSIST,
        supportedCategories = listOf(CategoryKey("music")),
        idPattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"),
    ),
    ANILIST(
        key = "anilist",
        usageMode = ExternalProviderUsageMode.DETAIL_ONLY_NO_STORE,
        supportedCategories = listOf(CategoryKey("animation")),
        idPattern = Regex("^[1-9][0-9]{0,11}$"),
    ),
    ;

    fun validExternalId(externalId: String): Boolean = idPattern.matches(externalId)

    fun supportsCategory(categoryKey: CategoryKey): Boolean = categoryKey in supportedCategories

    companion object {
        /** Duet-D16: Spotify is excluded from launch due to API analysis/profile restrictions. */
        val EXCLUDED_PROVIDERS: Set<String> = setOf("spotify")

        fun fromKey(raw: String): ExternalProviderKey? = entries.firstOrNull { it.key == raw }

        fun isExcluded(raw: String): Boolean = raw in EXCLUDED_PROVIDERS

        fun storageViolation(provider: String): String? =
            when {
                isExcluded(provider) -> "EXCLUDED"
                provider == ANILIST.key -> "NOT_STORABLE"
                else -> null
            }

        /**
         * Manual POST/PATCH cannot claim CATALOG_PERSIST provider IDs (tmdb, musicbrainz);
         * those must be created via POST /api/v1/external-providers/{provider}/imports.
         */
        fun manualWriteViolation(provider: String): String? =
            storageViolation(provider)
                ?: fromKey(provider)
                    ?.takeIf { it.usageMode == ExternalProviderUsageMode.CATALOG_PERSIST }
                    ?.let { "IMPORT_ONLY" }
    }
}

data class ExternalProviderPolicy(
    val provider: ExternalProviderKey,
    val enabled: Boolean,
    val nonCommercialOnly: Boolean,
) {
    val usageMode: ExternalProviderUsageMode get() = provider.usageMode
    val supportedCategories: List<CategoryKey> get() = provider.supportedCategories
}

data class ExternalContentSummary(
    val provider: ExternalProviderKey,
    val externalId: String,
    val categoryKey: CategoryKey,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val releaseDate: LocalDate?,
    val attributes: ContentAttributes,
)

data class ExternalContentDetail(
    val provider: ExternalProviderKey,
    val externalId: String,
    val categoryKey: CategoryKey,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val releaseDate: LocalDate?,
    val tags: List<String>,
    val attributes: ContentAttributes,
    val persisted: Boolean = false,
) {
    init {
        require(provider != ExternalProviderKey.ANILIST || !persisted) {
            "AniList detail lookups must never be persisted (D-V41-112, Duet-D18)"
        }
    }
}

data class ExternalImportCommand(
    val externalId: String,
    val categoryKey: CategoryKey?,
    val visibility: Visibility = Visibility.PUBLIC,
) {
    init {
        require(visibility == Visibility.PUBLIC) { "Imported content visibility must be PUBLIC" }
    }
}

internal object ExternalTextNormalizer {
    private const val ATTRIBUTE_TEXT_MAX = 500
    private val isoDate = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")

    fun title(
        raw: String?,
        fallback: String,
    ): String {
        val cleaned = clean(raw, ContentText.TITLE_MAX)
        return if (cleaned.isNullOrBlank()) clean(fallback, ContentText.TITLE_MAX) ?: "Untitled" else cleaned
    }

    fun optionalTitle(raw: String?): String? = clean(raw, ContentText.TITLE_MAX)?.takeIf { it.isNotBlank() }

    fun description(raw: String?): String? = clean(raw, ContentText.DESCRIPTION_MAX)?.takeIf { it.isNotBlank() }

    fun attributeText(raw: String?): String? = clean(raw, ATTRIBUTE_TEXT_MAX)?.takeIf { it.isNotBlank() }

    fun date(raw: String?): LocalDate? =
        raw?.takeIf(isoDate::matches)?.let { candidate ->
            runCatching { LocalDate.parse(candidate) }.getOrNull()
        }

    fun tags(candidates: Iterable<String>): List<String> =
        candidates
            .mapNotNull { candidate ->
                val trimmed = candidate.trim()
                if (ContentTag.violation(trimmed) == null) trimmed else null
            }.distinct()
            .take(ContentTag.MAX_ITEMS)

    private fun clean(
        raw: String?,
        maxCodePoints: Int,
    ): String? {
        val filtered =
            raw?.let { input ->
                buildString {
                    input.codePoints().forEach { cp ->
                        if (cp != 0 && Character.getType(cp) != Character.SURROGATE.toInt()) {
                            appendCodePoint(cp)
                        }
                    }
                }.trim()
            }
        return when {
            filtered.isNullOrEmpty() -> null
            filtered.codePointCount(0, filtered.length) <= maxCodePoints -> filtered
            else -> filtered.substring(0, filtered.offsetByCodePoints(0, maxCodePoints))
        }
    }
}
