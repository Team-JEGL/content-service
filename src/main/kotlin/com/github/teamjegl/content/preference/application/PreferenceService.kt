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

    fun findReview(reviewId: UUID): ContentReview?

    /** Reads the review `FOR UPDATE`. */
    fun lockReview(reviewId: UUID): ContentReview?

    fun updateReview(review: ContentReview)

    /** Live reviews of the content, newest first (creation time, then id, both descending). */
    fun reviews(
        contentId: UUID,
        page: PageRequest,
        viewerId: UUID,
        ownOnly: Boolean,
    ): Page<ContentReview>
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
        if (ownOnly && current == null) throw contentNotFound()
        val removed = current?.remove(clock.writeTime())
        if (removed != null) {
            store.updateLike(removed)
            outbox.append(PreferenceEvents.liked(removed, context.traceparent))
        }
        return store.likeState(contentId, userId, ownOnly)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun reviews(
        contentId: UUID,
        page: PageRequest,
        viewer: Viewer,
    ): Page<ContentReview> {
        val ownOnly = privateTarget(contentId, viewer)
        val reviews = store.reviews(contentId, page, viewer.principal.id, ownOnly)
        if (ownOnly && reviews.totalElements == 0L) throw contentNotFound()
        return reviews
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun review(
        contentId: UUID,
        reviewId: UUID,
        viewer: Viewer,
    ): ContentReview {
        val ownOnly = privateTarget(contentId, viewer)
        val review = store.findReview(reviewId)?.takeIf { it.contentId == contentId && !it.deleted }
        val viewerId = viewer.principal.id
        if (ownOnly && review?.authorId != viewerId) throw contentNotFound()
        return review?.takeIf { it.visibleTo(viewerId) } ?: throw reviewNotFound()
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

    @Transactional
    fun editReview(
        contentId: UUID,
        reviewId: UUID,
        body: String?,
        visibility: ReviewVisibility?,
        ifMatch: String?,
        context: WriteContext,
    ): ContentReview {
        requirePublicTarget(contentId, context.viewer)
        val current = ownReview(contentId, reviewId, context.viewer, ownOnly = false)
        if (current.deleted) throw reviewNotFound()
        if (ifMatch != null && !ETags.matches(ifMatch, current.version)) throw PreconditionFailed()
        val edited =
            current.edit(body ?: current.body, clock.writeTime(), visibility ?: current.visibility) ?: return current
        store.updateReview(edited)
        outbox.append(PreferenceEvents.reviewed(edited, context.traceparent))
        return edited
    }

    /** Deleting the caller's already deleted review succeeds again without a new version or event. */
    @Transactional
    fun deleteReview(
        contentId: UUID,
        reviewId: UUID,
        context: WriteContext,
    ) {
        val ownOnly = privateTarget(contentId, context.viewer, lock = true)
        val current = ownReview(contentId, reviewId, context.viewer, ownOnly)
        if (current.deleted) return
        val deleted = current.delete(clock.writeTime())
        store.updateReview(deleted)
        outbox.append(PreferenceEvents.reviewed(deleted, context.traceparent))
    }

    /** Locks the review and checks ownership without revealing reviews the caller cannot see. */
    private fun ownReview(
        contentId: UUID,
        reviewId: UUID,
        viewer: Viewer,
        ownOnly: Boolean,
    ): ContentReview {
        val review = store.lockReview(reviewId)?.takeIf { it.contentId == contentId }
        val viewerId = viewer.principal.id
        if (review?.authorId == viewerId) return review
        throw when {
            ownOnly -> contentNotFound()
            review == null || review.deleted || !review.visibleTo(viewerId) -> reviewNotFound()
            else -> ContentForbidden()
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
            (if (lock) contents.lock(contentId) else contents.find(contentId))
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
