package com.github.teamjegl.content.preference.application

import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.preference.domain.ReviewVisibility
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

@Component
class ReviewAccess(
    private val store: PreferenceStore,
    private val relationships: ReviewRelationships,
    @Value("\${content.social.budget-ms:500}") socialBudgetMs: Long,
    @Value("\${content.review.padding-ms:750}") paddingMs: Long,
) {
    init {
        require(socialBudgetMs > 0 && paddingMs > socialBudgetMs) {
            "Review padding must exceed the positive social timeout"
        }
    }

    private val lookupBudget = TimeUnit.MILLISECONDS.toNanos(socialBudgetMs)
    private val padding = TimeUnit.MILLISECONDS.toNanos(paddingMs)

    fun page(
        candidates: List<ContentReview>,
        request: PageRequest,
        viewer: UUID,
        startedAt: Long = System.nanoTime(),
    ): Page<ContentReview> {
        val deadline = startedAt + lookupBudget
        val authors = candidates.map { it.authorId }.distinct().filterNot { it == viewer }
        val results = mutableMapOf<UUID, ReviewRelationship>()
        for (batch in authors.asSequence().chunked(100)) {
            if (Thread.currentThread().isInterrupted || deadline - System.nanoTime() <= 0) break
            val result = relationships.lookup(viewer, batch, deadline)
            if (Thread.currentThread().isInterrupted || deadline - System.nanoTime() <= 0) break
            results.putAll(result)
        }
        val visible =
            candidates.filter {
                it.authorId == viewer || it.visibleToOther(results[it.authorId])
            }
        val start = minOf(request.offset, visible.size.toLong()).toInt()
        val end = start + minOf(request.size, visible.size - start)
        return Page(visible.subList(start, end), request, visible.size.toLong())
    }

    fun <T> single(
        contentId: UUID,
        reviewId: UUID,
        viewer: UUID,
        respond: (ContentReview?, Boolean) -> T,
    ): T {
        val start = System.nanoTime()
        try {
            val review = store.findReview(contentId, reviewId)
            val author = review?.takeUnless { it.deleted }?.authorId ?: viewer
            val result = relationships.lookup(viewer, listOf(author), start + lookupBudget)
            val visible = review?.authorId == viewer || review?.visibleToOther(result[author]) == true
            return respond(review, visible)
        } finally {
            // A spurious wakeup must not reveal a fast path.
            while (!Thread.currentThread().isInterrupted) {
                val remaining = padding - (System.nanoTime() - start)
                if (remaining <= 0) break
                LockSupport.parkNanos(remaining)
            }
        }
    }
}

private fun ContentReview.visibleToOther(relationship: ReviewRelationship?): Boolean =
    !deleted && relationship != null && !relationship.blocked &&
        (visibility == ReviewVisibility.PUBLIC || (visibility == ReviewVisibility.FOLLOWERS && relationship.following))
