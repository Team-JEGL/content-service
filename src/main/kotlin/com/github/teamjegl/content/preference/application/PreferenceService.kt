package com.github.teamjegl.content.preference.application

import com.github.teamjegl.content.catalog.application.ContentService
import com.github.teamjegl.content.catalog.application.ContentStore
import com.github.teamjegl.content.catalog.application.ETags
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.preference.domain.ContentLike
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.preference.domain.LikeState
import com.github.teamjegl.content.preference.domain.ReviewVisibility
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.ContentForbidden
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.PreconditionFailed
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentOutbox
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

interface PreferenceStore {
    /** Inserts the first like of a (content, user) pair; false when the pair already has a row. */
    fun insertLike(like: ContentLike): Boolean

    /** Reads the like of a pair `FOR UPDATE`, so changes of one pair run one at a time. */
    fun lockLike(
        contentId: UUID,
        userId: UUID,
    ): ContentLike?

    fun updateLike(like: ContentLike)

    fun likeState(
        contentId: UUID,
        userId: UUID,
        ownOnly: Boolean = false,
    ): LikeState

    /** Inserts a review; false when the author already has a live review of the content. */
    fun insertReview(review: ContentReview): Boolean

    fun findReview(
        contentId: UUID,
        reviewId: UUID,
        lock: Boolean = false,
    ): ContentReview?

    fun updateReview(review: ContentReview)

    /** Live, unmoderated reviews, newest first with descending id as tie-breaker. */
    fun reviews(
        contentId: UUID,
        onlyAuthor: UUID?,
    ): List<ContentReview>
}

/**
 * Likes and reviews (E4-01). Private approved content only allows access to the caller's existing preferences.
 * A visible, unapproved item returns 409 `CONTENT_NOT_APPROVED`.
 *
 * Likes are idempotent: liking an already liked item or removing an absent like returns the current state without a
 * new version or event. Each actual change is saved with its outbox event in the same transaction.
 */
@Service
class PreferenceService(
    private val contents: ContentStore,
    private val store: PreferenceStore,
    private val outbox: ContentOutbox,
    private val clock: Clock,
    private val access: ReviewAccess,
    private val transactions: TransactionTemplate,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun likeState(
        contentId: UUID,
        viewer: Viewer,
    ): LikeState {
        val ownOnly = privateTarget(contentId, viewer)
        val state = store.likeState(contentId, viewer.principal.id, ownOnly)
        if (ownOnly && !state.liked) throw contentNotFound()
        return state
    }

    @Transactional
    fun like(
        contentId: UUID,
        context: WriteContext,
    ): LikeState {
        requirePublicTarget(contentId, context.viewer)
        val userId = context.viewer.principal.id
        val now = clock.writeTime()
        val first = ContentLike.first(newId(), contentId, userId, now)
        // A concurrent first like of the same pair waits for the other insert and then finds its row.
        val changed =
            if (store.insertLike(first)) {
                first
            } else {
                checkNotNull(store.lockLike(contentId, userId)).add(now)?.also(store::updateLike)
            }
        changed?.let { outbox.append(PreferenceEvents.liked(it, context.traceparent)) }
        return store.likeState(contentId, userId)
    }

    @Transactional
    fun unlike(
        contentId: UUID,
        context: WriteContext,
    ): LikeState {
        val ownOnly = privateTarget(contentId, context.viewer, lock = true)
        val userId = context.viewer.principal.id
        val current = store.lockLike(contentId, userId)
        if (ownOnly && current?.active != true) throw contentNotFound()
        val removed = current?.remove(clock.writeTime())
        if (removed != null) {
            store.updateLike(removed)
            outbox.append(PreferenceEvents.liked(removed, context.traceparent))
        }
        return store.likeState(contentId, userId, ownOnly)
    }

    private val reviewSnapshot =
        TransactionTemplate(checkNotNull(transactions.transactionManager)).apply {
            isReadOnly = true
            isolationLevel = Isolation.REPEATABLE_READ.value()
        }

    fun reviews(
        contentId: UUID,
        page: PageRequest,
        viewer: Viewer,
    ): Page<ContentReview> {
        val viewerId = viewer.principal.id
        val startedAt = System.nanoTime()
        // End the database snapshot before waiting for token issuance or relationship batches.
        val candidates =
            checkNotNull(
                reviewSnapshot.execute {
                    val ownOnly = privateTarget(contentId, viewer)
                    val rows = store.reviews(contentId, viewerId.takeIf { ownOnly })
                    if (ownOnly && rows.isEmpty()) throw contentNotFound()
                    rows
                },
            )
        return access.page(candidates, page, viewerId, startedAt)
    }

    fun review(
        contentId: UUID,
        reviewId: UUID,
        viewer: Viewer,
    ): ContentReview =
        access.single(contentId, reviewId, viewer.principal.id) { review, visible ->
            val ownOnly = privateTarget(contentId, viewer)
            if (ownOnly && (review?.authorId != viewer.principal.id || review.deleted)) throw contentNotFound()
            review?.takeIf { visible && !it.deleted } ?: throw reviewNotFound()
        }

    @Transactional
    fun writeReview(
        contentId: UUID,
        body: String,
        visibility: ReviewVisibility,
        context: WriteContext,
    ): ContentReview {
        requirePublicTarget(contentId, context.viewer)
        val review =
            ContentReview.write(newId(), contentId, context.viewer.principal.id, body, clock.writeTime(), visibility)
        if (!store.insertReview(review)) throw ContentConflict(REVIEW_EXISTS)
        outbox.append(PreferenceEvents.reviewed(review, context.traceparent))
        return review
    }

    fun editReview(
        contentId: UUID,
        reviewId: UUID,
        body: String?,
        visibility: ReviewVisibility?,
        ifMatch: String?,
        context: WriteContext,
    ): ContentReview =
        changeReview(contentId, reviewId, context, editing = true) { current ->
            if (current.deleted) throw reviewNotFound()
            if (ifMatch != null && !ETags.matches(ifMatch, current.version)) throw PreconditionFailed()
            current.edit(body ?: current.body, clock.writeTime(), visibility ?: current.visibility)
        }

    fun deleteReview(
        contentId: UUID,
        reviewId: UUID,
        context: WriteContext,
    ) {
        changeReview(contentId, reviewId, context, editing = false) { current ->
            if (current.deleted) null else current.delete(clock.writeTime())
        }
    }

    private fun changeReview(
        contentId: UUID,
        reviewId: UUID,
        context: WriteContext,
        editing: Boolean,
        change: (ContentReview) -> ContentReview?,
    ): ContentReview {
        val viewerId = context.viewer.principal.id
        return access.single(contentId, reviewId, viewerId) { candidate, visible ->
            // Keep network I/O and timing padding outside the write transaction.
            checkNotNull(
                transactions.execute {
                    val ownOnly = privateTarget(contentId, context.viewer, lock = true)
                    val denial =
                        when {
                            ownOnly && (editing || candidate?.authorId != viewerId) -> contentNotFound()
                            !visible || candidate == null -> reviewNotFound()
                            candidate.authorId != viewerId -> ContentForbidden()
                            else -> null
                        }
                    if (denial != null) throw denial
                    val current = store.findReview(contentId, reviewId, lock = true) ?: throw reviewNotFound()
                    val updated = change(current) ?: return@execute current
                    store.updateReview(updated)
                    outbox.append(PreferenceEvents.reviewed(updated, context.traceparent))
                    updated
                },
            )
        }
    }

    private fun requirePublicTarget(
        contentId: UUID,
        viewer: Viewer,
    ) {
        if (privateTarget(contentId, viewer, lock = true)) throw contentNotFound()
    }

    private fun privateTarget(
        contentId: UUID,
        viewer: Viewer,
        lock: Boolean = false,
    ): Boolean {
        val content =
            (if (lock) contents.lock(contentId, shared = true) else contents.find(contentId))
                ?.takeIf { it.reviewStatus == ReviewStatus.APPROVED || it.visibleTo(viewer) }
                ?: throw contentNotFound()
        if (content.reviewStatus != ReviewStatus.APPROVED) throw ContentConflict(NOT_APPROVED)
        return content.visibility == Visibility.PRIVATE
    }

    companion object {
        const val NOT_APPROVED = "CONTENT_NOT_APPROVED"
        const val REVIEW_EXISTS = "CONTENT_REVIEW_EXISTS"
        const val REVIEW_NOT_FOUND = "CONTENT_REVIEW_NOT_FOUND"
    }
}

private fun Clock.writeTime() = instant().truncatedTo(ChronoUnit.MILLIS)

private fun reviewNotFound() = ResourceNotFound(PreferenceService.REVIEW_NOT_FOUND)

private fun contentNotFound() = ResourceNotFound(ContentService.NOT_FOUND)
