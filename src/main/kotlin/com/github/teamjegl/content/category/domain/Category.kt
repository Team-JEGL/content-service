package com.github.teamjegl.content.category.domain

import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.InvalidInput
import java.time.Instant
import java.util.UUID

/** Category key. Categories are data, so the key is a validated string and never an enum. */
data class CategoryKey(
    val value: String,
) {
    init {
        require(pattern.matches(value)) { "Invalid category key" }
    }

    override fun toString() = value

    companion object {
        private val pattern = Regex("^[a-z][a-z0-9-]{1,39}$")

        fun parse(raw: String): CategoryKey? = if (pattern.matches(raw)) CategoryKey(raw) else null
    }
}

/** BCP 47 language tag to display name. At least one name is required. */
class LocalizedNames(
    values: Map<String, String>,
) {
    val values: Map<String, String> = values.toSortedMap()

    init {
        require(violations(values).isEmpty()) { "Invalid localized names" }
    }

    fun merge(changes: Map<String, String>): LocalizedNames = LocalizedNames(values + changes)

    override fun equals(other: Any?) = other is LocalizedNames && other.values == values

    override fun hashCode() = values.hashCode()

    companion object {
        private val languageTag = Regex("^[a-z]{2,3}(-[A-Z]{2})?$")
        private const val MAX_LENGTH = 100

        /**
         * Returns (language tag, violation code) pairs; an empty tag stands for the whole object.
         * Length counts Unicode code points (JSON Schema `maxLength`), not UTF-16 units. A name must also be
         * storable in PostgreSQL JSONB, which rejects U+0000 and unpaired surrogates (`CHARACTER`).
         */
        fun violations(values: Map<String, String>): List<Pair<String, String>> {
            if (values.isEmpty()) return listOf("" to "MIN_PROPERTIES")
            return values.mapNotNull { (tag, name) ->
                when {
                    !languageTag.matches(tag) -> tag to "LANGUAGE_TAG"
                    name.codePointCount(0, name.length) !in 1..MAX_LENGTH -> tag to "LENGTH"
                    !storable(name) -> tag to "CHARACTER"
                    else -> null
                }
            }
        }

        private fun storable(name: String): Boolean =
            name.codePoints().noneMatch { it == 0 || Character.getType(it) == Character.SURROGATE.toInt() }
    }
}

sealed interface ParentChange {
    data object MoveToRoot : ParentChange

    data class MoveTo(
        val key: CategoryKey,
    ) : ParentChange
}

/** A merge-patch change. Null fields are left unchanged; [names] entries are added or replaced. */
data class CategoryChange(
    val parent: ParentChange? = null,
    val names: Map<String, String>? = null,
    val active: Boolean? = null,
) {
    val isEmpty: Boolean get() = parent == null && names == null && active == null
}

/** The requested new parent with its ancestor chain, starting at the parent itself and ending at a root. */
data class ParentCandidate(
    val category: Category,
    val lineage: List<CategoryKey>,
)

data class Category(
    val id: UUID,
    val key: CategoryKey,
    val parentKey: CategoryKey?,
    val names: LocalizedNames,
    val active: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun update(
        change: CategoryChange,
        newParent: ParentCandidate?,
        now: Instant,
    ): Category {
        require(!change.isEmpty) { "Empty category change" }
        val parentKey =
            when (val parent = change.parent) {
                null -> {
                    parentKey
                }

                ParentChange.MoveToRoot -> {
                    null
                }

                is ParentChange.MoveTo -> {
                    requireNotNull(newParent) { "Parent candidate is required" }
                    require(newParent.category.key == parent.key && newParent.lineage.first() == parent.key)
                    if (key in newParent.lineage) throw ContentConflict(PARENT_CYCLE)
                    if (parent.key != parentKey) requireUsableParent(newParent.category)
                    parent.key
                }
            }
        return copy(
            parentKey = parentKey,
            names = change.names?.let(names::merge) ?: names,
            active = change.active ?: active,
            updatedAt = now,
        )
    }

    companion object {
        const val PARENT_CYCLE = "CONTENT_PARENT_CYCLE"

        fun create(
            id: UUID,
            key: CategoryKey,
            parent: Category?,
            names: LocalizedNames,
            now: Instant,
        ): Category {
            parent?.let(::requireUsableParent)
            return Category(id, key, parent?.key, names, true, now, now)
        }

        private fun requireUsableParent(parent: Category) {
            if (!parent.active) throw InvalidInput("/parentKey", "INACTIVE")
        }
    }
}
