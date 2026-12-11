package com.github.teamjegl.content.catalog.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.ContentForbidden
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.PreconditionFailed
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.Unprocessable
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentOutbox
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

interface ContentStore {
    fun find(id: UUID): Content?

    /**
     * Reads the row with `FOR NO KEY UPDATE`: writes to one content item (and their outbox appends) run one at a
     * time, while foreign key checks of other rows that reference it (`FOR KEY SHARE`) do not wait for them.
     */
    fun lock(id: UUID): Content?

    /**
     * Whether the category may take new content: null when it does not exist. Reads with `FOR SHARE`, so a concurrent
     * deactivation waits for this transaction and a registration that read `active` commits before it.
     */
    fun categoryActive(key: CategoryKey): Boolean?

    /** The ids from [id] up through its ancestors, stopping early when [target] is reached. */
    fun lineageReaches(
        id: UUID,
        target: UUID,
    ): Boolean

    fun insert(content: Content)

    fun update(content: Content)

    /** Serializes parent changes until the transaction ends, so concurrent moves cannot form a cycle. */
    fun lockHierarchy()

    /**
     * Claims an Idempotency-Key for [contentId]. Returns the existing claim instead when the key was used before;
     * a concurrent claim of the same key waits until the first transaction ends.
     */
    fun claimKey(key: RegistrationKey): RegistrationKey?

    /** Keeps [content] as the first registration result of [key], so a retry reproduces it unchanged. */
    fun recordRegistration(
        key: RegistrationKey,
        content: Content,
    )

    /** The registration result kept for [key]. */
    fun registration(key: RegistrationKey): Content?
}

/** One Idempotency-Key of a registrant and the request it was first used with. */
data class RegistrationKey(
    val principal: UUID,
    val key: UUID,
    val requestHash: String,
    val contentId: UUID,
)

/** The request context of a write: who calls, the request trace and the Idempotency-Key data. */
data class WriteContext(
    val viewer: Viewer,
    val traceparent: String? = null,
)

sealed interface Registration {
    val content: Content

    data class Created(
        override val content: Content,
    ) : Registration

    /** The Idempotency-Key was used before with the same request: the first registration is returned. */
    data class Replayed(
        override val content: Content,
    ) : Registration
}

@Service
class ContentService(
    private val store: ContentStore,
    private val outbox: ContentOutbox,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun get(
        id: UUID,
        viewer: Viewer,
    ): Content = store.find(id)?.takeIf { it.visibleTo(viewer) } ?: throw notFound()

    @Transactional
    fun register(
        draft: ContentDraft,
        idempotencyKey: UUID,
        requestHash: String,
        context: WriteContext,
    ): Registration {
        val registrant = context.viewer.principal
        val claim = RegistrationKey(registrant.id, idempotencyKey, requestHash, newId())
        store.claimKey(claim)?.let { previous ->
            if (previous.requestHash != requestHash) throw Unprocessable("IDEMPOTENCY_KEY_MISMATCH")
            return Registration.Replayed(checkNotNull(store.registration(previous)))
        }
        requireUsableCategory(draft.categoryKey)
        draft.parentId?.let { requireVisibleParent(it, context.viewer) }
        val content = Content.register(claim.contentId, draft, registrant, now())
        store.insert(content)
        store.recordRegistration(claim, content)
        outbox.append(CatalogEvents.registered(content, traceparent = context.traceparent))
        return Registration.Created(content)
    }

    @Transactional
    fun update(
        id: UUID,
        change: ContentChange,
        ifMatch: String?,
        context: WriteContext,
    ): Content {
        // Lock order: the hierarchy lock before any row lock. Taking it after the row lock deadlocked two opposite
        // moves, because each move's foreign key check waits for the row the other one holds.
        if (change.parentId != null) store.lockHierarchy()
        val current = editable(id, ifMatch, context.viewer)
        if (change.categoryKey != null && change.categoryKey != current.categoryKey) {
            requireUsableCategory(change.categoryKey)
        }
        val parent = change.parentId?.value
        if (parent != null && parent != current.parentId) requireAcyclicParent(id, parent, context.viewer)
        val update = current.update(change, now()) ?: return current
        store.update(update.content)
        outbox.append(CatalogEvents.updated(update.content, update.changed, traceparent = context.traceparent))
        return update.content
    }

    /** Locks the row; hidden content is not found, visible content of someone else is forbidden (Q-09 open). */
    private fun editable(
        id: UUID,
        ifMatch: String?,
        viewer: Viewer,
    ): Content {
        val current = store.lock(id)?.takeIf { it.visibleTo(viewer) } ?: throw notFound()
        if (current.registeredBy != viewer.principal) throw ContentForbidden()
        return current.also { requireMatch(ifMatch, it.version) }
    }

    private fun requireMatch(
        ifMatch: String?,
        version: Int,
    ) {
        if (ifMatch != null && !ETags.matches(ifMatch, version)) throw PreconditionFailed()
    }

    private fun requireAcyclicParent(
        id: UUID,
        parent: UUID,
        viewer: Viewer,
    ) {
        requireVisibleParent(parent, viewer)
        if (parent == id || store.lineageReaches(parent, id)) throw ContentConflict(PARENT_CYCLE)
    }

    private fun requireUsableCategory(key: CategoryKey) {
        when (store.categoryActive(key)) {
            null -> throw InvalidInput("/categoryKey", "NOT_FOUND")
            false -> throw InvalidInput("/categoryKey", "INACTIVE")
            true -> Unit
        }
    }

    private fun requireVisibleParent(
        id: UUID,
        viewer: Viewer,
    ) {
        if (store.find(id)?.visibleTo(viewer) != true) throw InvalidInput("/parentId", "NOT_FOUND")
    }

    private fun notFound() = ResourceNotFound(NOT_FOUND)

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MILLIS)

    companion object {
        const val NOT_FOUND = "CONTENT_NOT_FOUND"
        const val PARENT_CYCLE = "CONTENT_PARENT_CYCLE"
    }
}

/** Strong entity tags derived from the content version: `"<version>"`. */
object ETags {
    fun of(version: Int) = "\"$version\""

    /** RFC 9110 If-Match: `*` or a list of entity tags; weak tags never match (strong comparison). */
    fun matches(
        header: String,
        version: Int,
    ): Boolean {
        val tags = header.split(',').map(String::trim)
        return tags.any { it == "*" || it == of(version) }
    }
}
