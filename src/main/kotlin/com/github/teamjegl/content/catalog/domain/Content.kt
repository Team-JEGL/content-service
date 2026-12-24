package com.github.teamjegl.content.catalog.domain

import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** PUBLIC = every signed-in user once approved, PRIVATE = the registrant (and reviewers) only. */
enum class Visibility { PUBLIC, PRIVATE }

enum class ReviewStatus { PENDING, APPROVED, REJECTED }

enum class PrincipalType { USER, GROUP, SYSTEM }

/** platform-common PrincipalRef 1.0.0. */
data class PrincipalRef(
    val type: PrincipalType,
    val id: UUID,
)

/** Who is reading: [reviewer] callers hold the review authority and see every content item. */
data class Viewer(
    val principal: PrincipalRef,
    val reviewer: Boolean,
)

/** The `changedFields` vocabulary of `content.catalog.item-updated.v1`, in contract order. */
enum class ContentField(
    val json: String,
) {
    CATEGORY_KEY("categoryKey"),
    TITLE("title"),
    ORIGINAL_TITLE("originalTitle"),
    DESCRIPTION("description"),
    PARENT_ID("parentId"),
    TAGS("tags"),
    EXTERNAL_IDS("externalIds"),
    RELEASE_DATE("releaseDate"),
    ATTRIBUTES("attributes"),
    VISIBILITY("visibility"),
}

/** Text rules shared by the catalog fields. */
object ContentText {
    const val TITLE_MAX = 200
    const val DESCRIPTION_MAX = 5000

    /**
     * Length counts Unicode code points (JSON Schema `maxLength`). PostgreSQL text cannot hold U+0000 and the JSON
     * cannot carry unpaired surrogates, so both are `CHARACTER` violations.
     */
    fun violation(
        value: String,
        min: Int,
        max: Int,
    ): String? =
        when {
            value.codePointCount(0, value.length) !in min..max -> "LENGTH"
            !storable(value) -> "CHARACTER"
            else -> null
        }

    private fun storable(value: String): Boolean =
        value.codePoints().noneMatch { it == 0 || Character.getType(it) == Character.SURROGATE.toInt() }
}

/** An opaque identifier scoped to its provider. */
data class ExternalId(
    val provider: String,
    val id: String,
) {
    init {
        require(validProvider(provider) && idViolation(id) == null)
    }

    companion object {
        const val MAX_ITEMS = 10
        private const val MAX_ID_LENGTH = 128
        private val providerPattern = Regex("^[a-z][a-z0-9-]{1,39}$")

        fun validProvider(value: String): Boolean = providerPattern.matches(value)

        fun idViolation(value: String): String? = ContentText.violation(value, 1, MAX_ID_LENGTH)
    }
}

/** The contract's technical tag format. The value is stored as submitted. */
object ContentTag {
    const val MAX_ITEMS = 20
    private const val MAX_LENGTH = 50
    private val pattern = Regex("""^[^\s\p{Z}\uFEFF,#]([^,#]*[^\s\p{Z}\uFEFF,#])?$""")

    fun violation(value: String): String? {
        val textViolation = ContentText.violation(value, 1, MAX_LENGTH)
        return textViolation ?: if (pattern.matches(value)) null else "PATTERN"
    }

    fun validList(tags: List<String>): Boolean =
        tags.size <= MAX_ITEMS && tags.toSet().size == tags.size && tags.all { violation(it) == null }
}

/**
 * Category specific attributes: a flat map of string (≤ 500 code points), number or boolean values. Numbers are
 * kept as [BigDecimal] without trailing zeros, so `12` and `12.0` are the same value.
 */
class ContentAttributes(
    values: Map<String, Any>,
) {
    val values: Map<String, Any> = values.mapValues { (_, value) -> normalize(value) }.toSortedMap()

    init {
        require(violations(values).isEmpty()) { "Invalid content attributes" }
    }

    fun merge(changes: Map<String, Any>): ContentAttributes = ContentAttributes(values + changes)

    override fun equals(other: Any?) = other is ContentAttributes && other.values == values

    override fun hashCode() = values.hashCode()

    override fun toString() = values.toString()

    companion object {
        const val MAX_PROPERTIES = 50
        private const val MAX_TEXT = 500
        private val name = Regex("^[a-z][a-zA-Z0-9]{0,39}$")

        /** (attribute name, violation code) pairs; an empty name stands for the whole object. */
        fun violations(values: Map<String, Any?>): List<Pair<String, String>> {
            if (values.size > MAX_PROPERTIES) return listOf("" to "MAX_PROPERTIES")
            return values.mapNotNull { (key, value) ->
                when {
                    !name.matches(key) -> key to "PATTERN"
                    value is String -> ContentText.violation(value, 0, MAX_TEXT)?.let { key to it }
                    value is BigDecimal || value is Boolean -> null
                    else -> key to "TYPE"
                }
            }
        }

        /** `120`, `120.0` and `1.2E+2` all become `120`, so numbers compare and serialize in plain form. */
        private fun normalize(value: Any): Any {
            if (value !is BigDecimal) return value
            val stripped = value.stripTrailingZeros()
            return if (stripped.scale() < 0) stripped.setScale(0) else stripped
        }
    }
}

/** A registration request after validation. */
data class ContentDraft(
    val categoryKey: CategoryKey,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val parentId: UUID?,
    val releaseDate: LocalDate?,
    val attributes: ContentAttributes,
    val visibility: Visibility,
    val tags: List<String> = emptyList(),
    val externalIds: List<ExternalId> = emptyList(),
)

/** A merge-patch assignment of a nullable field: `Assign(null)` clears it, a missing [Assign] leaves it alone. */
data class Assign<out T>(
    val value: T,
)

/** The assigned value, or [current] when the field is not part of the change. */
fun <T> Assign<T>?.or(current: T): T = if (this == null) current else value

/** A merge-patch change. Null members are left unchanged; [attributes] entries are added or replaced. */
data class ContentChange(
    val categoryKey: CategoryKey? = null,
    val title: String? = null,
    val originalTitle: Assign<String?>? = null,
    val description: Assign<String?>? = null,
    val parentId: Assign<UUID?>? = null,
    val releaseDate: Assign<LocalDate?>? = null,
    val attributes: Map<String, Any>? = null,
    val visibility: Visibility? = null,
    val tags: List<String>? = null,
    val externalIds: List<ExternalId>? = null,
) {
    val isEmpty: Boolean
        get() =
            listOf(
                categoryKey,
                title,
                originalTitle,
                description,
                parentId,
                releaseDate,
                attributes,
                visibility,
                tags,
                externalIds,
            ).all { it == null }

    fun touchesProviderDerivedFields(): Boolean =
        categoryKey != null ||
            title != null ||
            originalTitle != null ||
            description != null ||
            releaseDate != null ||
            attributes != null ||
            tags != null ||
            externalIds != null
}

data class ContentUpdate(
    val content: Content,
    val changed: Set<ContentField>,
)

data class Content(
    val id: UUID,
    val categoryKey: CategoryKey,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val parentId: UUID?,
    val releaseDate: LocalDate?,
    val attributes: ContentAttributes,
    val visibility: Visibility,
    val reviewStatus: ReviewStatus,
    val registeredBy: PrincipalRef,
    val version: Int,
    val createdAt: Instant,
    val updatedAt: Instant,
    val tags: List<String> = emptyList(),
    val externalIds: List<ExternalId> = emptyList(),
    val externalImported: Boolean = false,
) {
    init {
        require(ContentText.violation(title, 1, ContentText.TITLE_MAX) == null) { "Invalid title" }
        require(originalTitle == null || ContentText.violation(originalTitle, 0, ContentText.TITLE_MAX) == null)
        require(description == null || ContentText.violation(description, 0, ContentText.DESCRIPTION_MAX) == null)
        require(parentId != id) { "Content cannot be its own parent" }
        require(ContentTag.validList(tags)) { "Invalid tags" }
        require(externalIds.size <= ExternalId.MAX_ITEMS)
        require(version >= 1 && updatedAt >= createdAt)
    }

    /** The registrant and reviewers see everything; other users only see approved public content. */
    fun visibleTo(viewer: Viewer): Boolean =
        viewer.reviewer || viewer.principal == registeredBy ||
            (reviewStatus == ReviewStatus.APPROVED && visibility == Visibility.PUBLIC)

    fun decideReview(
        decision: ReviewStatus,
        now: Instant,
    ): Content {
        require(decision != ReviewStatus.PENDING)
        if (reviewStatus != ReviewStatus.PENDING) throw ContentConflict("CONTENT_REVIEW_NOT_PENDING")
        val nextExternalIds = if (decision == ReviewStatus.REJECTED) emptyList() else externalIds
        return copy(
            reviewStatus = decision,
            externalIds = nextExternalIds,
            version = version + 1,
            updatedAt = maxOf(updatedAt, now),
        )
    }

    /**
     * Applies [change]; returns null when no field actually changes and [resetToPending] is false.
     */
    fun update(
        change: ContentChange,
        now: Instant,
        resetToPending: Boolean = false,
    ): ContentUpdate? {
        requireModifiable(change)
        change.attributes?.let(::requireMergeable)
        val next =
            copy(
                categoryKey = change.categoryKey ?: categoryKey,
                title = change.title ?: title,
                originalTitle = change.originalTitle.or(originalTitle),
                description = change.description.or(description),
                parentId = change.parentId.or(parentId),
                releaseDate = change.releaseDate.or(releaseDate),
                attributes = change.attributes?.let(attributes::merge) ?: attributes,
                visibility = change.visibility ?: visibility,
                tags = change.tags ?: tags,
                externalIds = change.externalIds ?: externalIds,
                reviewStatus = if (resetToPending) ReviewStatus.PENDING else reviewStatus,
            )
        val changed = ContentField.entries.filter { field -> value(field) != next.value(field) }.toSet()
        val statusChanged = resetToPending && reviewStatus != ReviewStatus.PENDING
        if (changed.isEmpty() && !statusChanged) return null
        return ContentUpdate(next.copy(version = version + 1, updatedAt = now), changed)
    }

    private fun requireModifiable(change: ContentChange) {
        if (externalImported && change.touchesProviderDerivedFields()) {
            throw ContentConflict(IMPORTED_FIELDS_IMMUTABLE)
        }
        if (reviewStatus == ReviewStatus.REJECTED && !change.externalIds.isNullOrEmpty()) {
            throw ContentConflict(REJECTED_EXTERNAL_ID_FORBIDDEN)
        }
    }

    /** Attribute changes are checked alone by the request reader; the merged result must fit the limit too. */
    private fun requireMergeable(changes: Map<String, Any>) {
        val violations = ContentAttributes.violations(attributes.values + changes)
        if (violations.isNotEmpty()) {
            throw InvalidInput(violations.map { (name, code) -> FieldViolation(pointer(name), code) })
        }
    }

    private fun pointer(name: String) = if (name.isEmpty()) "/attributes" else "/attributes/$name"

    private fun value(field: ContentField): Any? =
        when (field) {
            ContentField.CATEGORY_KEY -> categoryKey
            ContentField.TITLE -> title
            ContentField.ORIGINAL_TITLE -> originalTitle
            ContentField.DESCRIPTION -> description
            ContentField.PARENT_ID -> parentId
            ContentField.TAGS -> tags
            ContentField.EXTERNAL_IDS -> externalIds
            ContentField.RELEASE_DATE -> releaseDate
            ContentField.ATTRIBUTES -> attributes
            ContentField.VISIBILITY -> visibility
        }

    companion object {
        const val IMPORTED_FIELDS_IMMUTABLE = "CONTENT_IMPORTED_FIELDS_IMMUTABLE"
        const val REJECTED_EXTERNAL_ID_FORBIDDEN = "CONTENT_REJECTED_EXTERNAL_ID_FORBIDDEN"

        /** D-V41-18: users register content and an administrator reviews it before it becomes public. */
        fun register(
            id: UUID,
            draft: ContentDraft,
            registeredBy: PrincipalRef,
            now: Instant,
        ) = create(id, draft, ReviewStatus.PENDING, registeredBy, now, externalImported = false)

        /** D-V41-67·D-V41-112: provider-verified content is registered and approved immediately. */
        fun registerApproved(
            id: UUID,
            draft: ContentDraft,
            registeredBy: PrincipalRef,
            now: Instant,
        ) = create(id, draft, ReviewStatus.APPROVED, registeredBy, now, externalImported = true)

        @Suppress("LongParameterList")
        private fun create(
            id: UUID,
            draft: ContentDraft,
            reviewStatus: ReviewStatus,
            registeredBy: PrincipalRef,
            now: Instant,
            externalImported: Boolean,
        ) = Content(
            id = id,
            categoryKey = draft.categoryKey,
            title = draft.title,
            originalTitle = draft.originalTitle,
            description = draft.description,
            parentId = draft.parentId,
            releaseDate = draft.releaseDate,
            attributes = draft.attributes,
            visibility = draft.visibility,
            tags = draft.tags,
            externalIds = draft.externalIds,
            externalImported = externalImported,
            reviewStatus = reviewStatus,
            registeredBy = registeredBy,
            version = 1,
            createdAt = now,
            updatedAt = now,
        )
    }
}
