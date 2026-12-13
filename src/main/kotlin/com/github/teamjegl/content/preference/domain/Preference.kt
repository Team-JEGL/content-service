package com.github.teamjegl.content.preference.domain

import com.github.teamjegl.content.catalog.domain.ContentText
import java.time.Instant
import java.util.UUID

/**
 * One user's like of one content item (E4-01). The row of a (content, user) pair is kept after the like is removed,
 * so [likeId] stays the same when the user likes the content again and [version] continues from the last value
 * (E1-D09: a producer keeps the last version of a deleted entity and continues it on re-creation).
 */
data class ContentLike(
    val likeId: UUID,
    val contentId: UUID,
    val userId: UUID,
    val active: Boolean,
    val version: Int,
    val changedAt: Instant,
) {
    init {
        require(version >= 1)
    }

    /** Null when the like is already active: liking twice changes nothing and produces no event. */
    fun add(now: Instant): ContentLike? = if (active) null else next(active = true, now)

    /** Null when the like is not active: removing twice changes nothing and produces no event. */
    fun remove(now: Instant): ContentLike? = if (active) next(active = false, now) else null

    private fun next(
        active: Boolean,
        now: Instant,
    ) = copy(active = active, version = version + 1, changedAt = maxOf(changedAt, now))

    companion object {
        fun first(
            likeId: UUID,
            contentId: UUID,
            userId: UUID,
            now: Instant,
        ) = ContentLike(likeId, contentId, userId, active = true, version = 1, changedAt = now)
    }
}

/** What a caller sees about the likes of one content item. */
data class LikeState(
    val contentId: UUID,
    val liked: Boolean,
    val likeCount: Long,
)

enum class ReviewVisibility { PUBLIC, FOLLOWERS, PRIVATE }

/**
 * A user's review (후기) of one content item (E4-01). A user has at most one live review per content item. Deleting
 * keeps the row with [deletedAt] set, so the last version survives; a later review by the same user is a new review
 * with a new id.
 */
data class ContentReview(
    val reviewId: UUID,
    val contentId: UUID,
    val authorId: UUID,
    val body: String,
    val version: Int,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant? = null,
    val visibility: ReviewVisibility = ReviewVisibility.PUBLIC,
) {
    init {
        require(ReviewText.violation(body) == null) { "Invalid review body" }
        require(version >= 1 && updatedAt >= createdAt)
    }

    val deleted: Boolean get() = deletedAt != null

    fun visibleTo(viewerId: UUID): Boolean = authorId == viewerId || visibility == ReviewVisibility.PUBLIC

    /** Null when neither field changes. */
    fun edit(
        newBody: String,
        now: Instant,
        newVisibility: ReviewVisibility = visibility,
    ): ContentReview? {
        check(!deleted) { "A deleted review cannot be edited" }
        if (newBody == body && newVisibility == visibility) return null
        return copy(
            body = newBody,
            visibility = newVisibility,
            version = version + 1,
            updatedAt = maxOf(updatedAt, now),
        )
    }

    fun delete(now: Instant): ContentReview {
        check(!deleted) { "The review is already deleted" }
        val at = maxOf(updatedAt, now)
        return copy(version = version + 1, updatedAt = at, deletedAt = at)
    }

    companion object {
        fun write(
            reviewId: UUID,
            contentId: UUID,
            authorId: UUID,
            body: String,
            now: Instant,
            visibility: ReviewVisibility = ReviewVisibility.PUBLIC,
        ) = ContentReview(
            reviewId,
            contentId,
            authorId,
            body,
            version = 1,
            createdAt = now,
            updatedAt = now,
            visibility = visibility,
        )
    }
}

/** Review text rules. */
object ReviewText {
    const val MAX = 2000

    fun violation(value: String): String? = ContentText.violation(value, 1, MAX)
}
