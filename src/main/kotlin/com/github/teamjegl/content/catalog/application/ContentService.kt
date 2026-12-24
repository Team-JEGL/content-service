package com.github.teamjegl.content.catalog.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.ContentForbidden
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.PreconditionFailed
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.Unprocessable
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentOutbox
import com.github.teamjegl.content.webfiction.application.WebFictionRequestCoordinator
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

interface ContentStore {
    fun find(id: UUID): Content?

    /**
     * Shared preference locks use `FOR SHARE` to keep visibility stable.
     * By default, `FOR NO KEY UPDATE` serializes writes to one content item and their outbox appends,
     * while foreign key checks of other rows that reference it (`FOR KEY SHARE`) do not wait for them.
     */
    fun lock(
        id: UUID,
        shared: Boolean = false,
    ): Content?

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

    fun update(
        content: Content,
        previousExternalIds: List<ExternalId> = content.externalIds,
    )

    /** Serializes parent changes until the transaction ends, so concurrent moves cannot form a cycle. */
    fun lockHierarchy()

    /**
     * Claims an Idempotency-Key for a caller and operation. Returns the existing claim when the key was used before;
     * a concurrent claim of the same key waits until the first transaction ends.
     */
    fun claimKey(key: ContentWriteKey): ContentWriteKey?

    /** Keeps [content] as the first result of [key], so a retry reproduces it unchanged. */
    fun recordResult(
        key: ContentWriteKey,
        content: Content,
    )

    /** The original result kept for [key]. */
    fun result(key: ContentWriteKey): Content?
}

enum class ContentWriteOperation { REGISTER, REVIEW, EXTERNAL_IMPORT }

/** One Idempotency-Key of a caller and the request it was first used with. */
data class ContentWriteKey(
    val operation: ContentWriteOperation,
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
    private val searchStore: ContentSearchStore,
    private val outbox: ContentOutbox,
    private val webFiction: WebFictionRequestCoordinator,
    private val transactions: TransactionTemplate,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun get(
        id: UUID,
        viewer: Viewer,
    ): Content = visibleDetail(store.find(id), viewer)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getByExternalId(
        externalId: ExternalId,
        viewer: Viewer,
    ): Content = visibleDetail(searchStore.findByExternalId(externalId), viewer)

    private fun visibleDetail(
        found: Content?,
        viewer: Viewer,
    ): Content {
        val content = found?.takeIf { it.visibleTo(viewer) } ?: throw notFound()
        return maskParents(listOf(content), viewer).single()
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun search(
        filter: ContentSearch,
        viewer: Viewer,
    ): Page<Content> {
        // A guessed parent ID must not reveal its association through results or page totals.
        if (filter.parentId != null && store.find(filter.parentId)?.visibleTo(viewer) != true) {
            return Page(emptyList(), filter.page, 0)
        }
        val found = searchStore.search(filter, viewer)
        return found.copy(items = maskParents(found.items, viewer))
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun children(
        parentId: UUID,
        page: PageRequest,
        viewer: Viewer,
    ): Page<Content> {
        if (store.find(parentId)?.visibleTo(viewer) != true) throw notFound()
        return searchStore.children(parentId, page, viewer)
    }

    private fun maskParents(
        contents: List<Content>,
        viewer: Viewer,
    ): List<Content> {
        val parents = contents.mapNotNull(Content::parentId).toSet()
        if (parents.isEmpty()) return contents
        val visibleParents =
            searchStore
                .findAll(parents)
                .filter { it.visibleTo(viewer) }
                .map(Content::id)
                .toSet()
        return contents.map { item ->
            if (item.parentId == null || item.parentId in visibleParents) item else item.copy(parentId = null)
        }
    }

    fun register(
        draft: ContentDraft,
        idempotencyKey: UUID,
        requestHash: String,
        context: WriteContext,
    ): Registration {
        val result =
            checkNotNull(
                transactions.execute {
                    val registrant = context.viewer.principal
                    val claim =
                        ContentWriteKey(
                            ContentWriteOperation.REGISTER,
                            registrant.id,
                            idempotencyKey,
                            requestHash,
                            newId(),
                        )
                    // A replay reproduces the stored snapshot, but a hidden parent must stay masked.
                    val replayed = replay(claim)
                    if (replayed != null) {
                        Registration.Replayed(maskParents(listOf(replayed), context.viewer).single())
                    } else {
                        requireUsableCategory(draft.categoryKey)
                        webFiction.beforeRegister(draft)
                        draft.parentId?.let { requireVisibleParent(it, context.viewer) }
                        val content = Content.register(claim.contentId, draft, registrant, clock.writeTime())
                        store.insert(content)
                        store.recordResult(claim, content)
                        webFiction.recordPendingWorkflow(content, resetExisting = true)
                        outbox.append(CatalogEvents.registered(content, traceparent = context.traceparent))
                        Registration.Created(content)
                    }
                },
            )
        if (result is Registration.Created) {
            webFiction.runAiPrecheckIfEnabled(result.content)
        }
        return result
    }

    @Transactional
    fun decideReview(
        id: UUID,
        decision: ReviewStatus,
        idempotencyKey: UUID,
        context: WriteContext,
    ): Content {
        val reviewer = context.viewer
        if (!reviewer.reviewer) throw ContentForbidden()
        // The decision is the only varying request field until Q-09 defines reason codes.
        val claim =
            ContentWriteKey(ContentWriteOperation.REVIEW, reviewer.principal.id, idempotencyKey, decision.name, id)
        replay(claim)?.let { return it }

        val current = store.lock(id) ?: throw notFound()
        val decided = current.decideReview(decision, clock.writeTime())
        store.update(decided, current.externalIds)
        store.recordResult(claim, decided)
        webFiction.afterReviewDecision(decided, reviewer.principal)
        val traceparent = context.traceparent
        val decidedAt = decided.updatedAt
        val event =
            when (decided.reviewStatus) {
                ReviewStatus.APPROVED -> {
                    CatalogEvents.approved(decided, reviewer.principal, decidedAt, traceparent = traceparent)
                }

                ReviewStatus.REJECTED -> {
                    CatalogEvents.rejected(decided, reviewer.principal, null, decidedAt, traceparent = traceparent)
                }

                ReviewStatus.PENDING -> {
                    error("A review decision cannot leave content pending")
                }
            }
        outbox.append(event)
        return decided
    }

    fun update(
        id: UUID,
        change: ContentChange,
        ifMatch: String?,
        context: WriteContext,
    ): Content {
        val outcome =
            checkNotNull(
                transactions.execute {
                    // Lock order: the hierarchy lock before any row lock to avoid deadlocks on opposite moves.
                    if (change.parentId != null) store.lockHierarchy()
                    val current = editable(id, ifMatch, context.viewer)
                    current.requireModifiable(change)
                    if (change.categoryKey != null && change.categoryKey != current.categoryKey) {
                        requireUsableCategory(change.categoryKey)
                    }
                    val parent = change.parentId?.value
                    if (parent != null && parent != current.parentId) requireAcyclicParent(id, parent, context.viewer)
                    webFiction.beforeUpdate(current, change)
                    val resetToPending = webFiction.requiresReverificationOnUpdate(current, change)
                    val update = current.update(change, clock.writeTime(), resetToPending = resetToPending)
                    var runAiPrecheck = false
                    if (update != null) {
                        store.update(update.content, current.externalIds)
                        runAiPrecheck = webFiction.recordPendingWorkflow(update.content, resetExisting = resetToPending)
                        outbox.append(
                            CatalogEvents.updated(update.content, update.changed, traceparent = context.traceparent),
                        )
                    }
                    val latest = update?.content ?: current
                    UpdateOutcome(
                        content = latest,
                        masked = maskParents(listOf(latest), context.viewer).single(),
                        runAiPrecheck = runAiPrecheck,
                    )
                },
            )
        if (outcome.runAiPrecheck) {
            webFiction.runAiPrecheckIfEnabled(outcome.content)
        }
        return outcome.masked
    }

    private data class UpdateOutcome(
        val content: Content,
        val masked: Content,
        val runAiPrecheck: Boolean,
    )

    private fun replay(claim: ContentWriteKey): Content? {
        val previous = store.claimKey(claim) ?: return null
        val differentTarget = claim.operation == ContentWriteOperation.REVIEW && previous.contentId != claim.contentId
        if (differentTarget || previous.requestHash != claim.requestHash) {
            throw Unprocessable("IDEMPOTENCY_KEY_MISMATCH")
        }
        return checkNotNull(store.result(previous))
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

    companion object {
        const val NOT_FOUND = "CONTENT_NOT_FOUND"
        const val PARENT_CYCLE = "CONTENT_PARENT_CYCLE"
    }
}

private fun requireMatch(
    ifMatch: String?,
    version: Int,
) {
    if (ifMatch != null && !ETags.matches(ifMatch, version)) throw PreconditionFailed()
}

private fun Clock.writeTime() = instant().truncatedTo(ChronoUnit.MILLIS)

private fun notFound() = ResourceNotFound(ContentService.NOT_FOUND)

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
