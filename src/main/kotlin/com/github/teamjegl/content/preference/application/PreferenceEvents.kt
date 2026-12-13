package com.github.teamjegl.content.preference.application

import com.github.teamjegl.content.preference.domain.ContentLike
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentEvent
import com.github.teamjegl.content.shared.event.ContentEvents
import java.util.UUID

/**
 * Typed builders for the `content.preference.events` types of E4-01. Every type is a state change under the
 * E1-D09 v2 rules: `data.version` is required, increases by one per change of its entity (`likeId` or
 * `reviewId`) and is written with the change in one transaction. The entity id is the subject id and the partition
 * key, so the events of one like or one review keep their first publication order (D-V41-25).
 *
 * Review text is not part of any event: consumers that need it read the API, where visibility is enforced.
 */
object PreferenceEvents {
    const val LIKE_ADDED = "content.preference.like-added.v1"
    const val LIKE_REMOVED = "content.preference.like-removed.v1"
    const val REVIEW_CREATED = "content.preference.review-created.v1"
    const val REVIEW_UPDATED = "content.preference.review-updated.v1"
    const val REVIEW_DELETED = "content.preference.review-deleted.v1"

    fun liked(
        like: ContentLike,
        traceparent: String? = null,
        id: UUID = newId(),
    ): ContentEvent {
        val type = if (like.active) LIKE_ADDED else LIKE_REMOVED
        val data =
            linkedMapOf(
                "likeId" to like.likeId.toString(),
                "contentId" to like.contentId.toString(),
                "user" to user(like.userId),
                "version" to like.version,
                (if (like.active) "likedAt" else "removedAt") to like.changedAt.toString(),
            )
        return ContentEvents.build(type, "like", like.likeId, like.changedAt, data, traceparent = traceparent, id = id)
    }

    fun reviewed(
        review: ContentReview,
        traceparent: String? = null,
        id: UUID = newId(),
    ): ContentEvent {
        val (type, timeField) =
            when {
                review.deleted -> REVIEW_DELETED to "deletedAt"
                review.version == 1 -> REVIEW_CREATED to "createdAt"
                else -> REVIEW_UPDATED to "updatedAt"
            }
        val data =
            linkedMapOf(
                "reviewId" to review.reviewId.toString(),
                "contentId" to review.contentId.toString(),
                "author" to user(review.authorId),
                "visibility" to review.visibility.name,
                "version" to review.version,
                timeField to review.updatedAt.toString(),
            )
        return ContentEvents.build(
            type,
            "review",
            review.reviewId,
            review.updatedAt,
            data,
            traceparent = traceparent,
            id = id,
        )
    }

    private fun user(id: UUID) = linkedMapOf("type" to "USER", "id" to id.toString())
}
