package com.github.teamjegl.content.category.application

import com.github.teamjegl.content.category.domain.Category
import com.github.teamjegl.content.category.domain.CategoryChange
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.category.domain.LocalizedNames
import com.github.teamjegl.content.category.domain.ParentCandidate
import com.github.teamjegl.content.category.domain.ParentChange
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.newId
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit

interface CategoryStore {
    fun find(key: CategoryKey): Category?

    /**
     * The key itself followed by its ancestors up to the root; empty when the key does not exist. With [stopAt] the
     * walk ends at that ancestor (included), so a cycle check stops as soon as it finds the category being moved.
     */
    fun lineage(
        key: CategoryKey,
        stopAt: CategoryKey? = null,
    ): List<CategoryKey>

    fun page(
        parent: CategoryKey?,
        request: PageRequest,
    ): Page<Category>

    fun insert(category: Category)

    fun update(category: Category)

    /** Serializes hierarchy changes until the current transaction ends, so concurrent moves cannot form a cycle. */
    fun lockHierarchy()
}

data class NewCategory(
    val key: CategoryKey,
    val parentKey: CategoryKey?,
    val names: LocalizedNames,
)

@Service
class CategoryService(
    private val store: CategoryStore,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun list(
        parent: CategoryKey?,
        request: PageRequest,
    ): Page<Category> = store.page(parent, request)

    @Transactional
    fun create(command: NewCategory): Category {
        store.lockHierarchy()
        if (store.find(command.key) != null) throw ContentConflict(KEY_EXISTS)
        val parent = command.parentKey?.let(::existingParent)
        return insert(Category.create(newId(), command.key, parent, command.names, now()))
    }

    private fun existingParent(key: CategoryKey) = store.find(key) ?: throw InvalidInput("/parentKey", "NOT_FOUND")

    private fun insert(category: Category): Category {
        try {
            store.insert(category)
        } catch (_: DuplicateKeyException) {
            throw ContentConflict(KEY_EXISTS)
        }
        return category
    }

    @Transactional
    fun update(
        key: CategoryKey,
        change: CategoryChange,
    ): Category {
        store.lockHierarchy()
        val current = store.find(key) ?: throw ResourceNotFound()
        val candidate =
            (change.parent as? ParentChange.MoveTo)?.let { move ->
                ParentCandidate(existingParent(move.key), store.lineage(move.key, stopAt = key))
            }
        val updated = current.update(change, candidate, now())
        store.update(updated)
        return updated
    }

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MILLIS)

    private companion object {
        const val KEY_EXISTS = "CONTENT_CATEGORY_KEY_EXISTS"
    }
}
