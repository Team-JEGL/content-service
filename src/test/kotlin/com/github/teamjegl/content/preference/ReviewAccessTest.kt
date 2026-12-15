package com.github.teamjegl.content.preference

import com.github.teamjegl.content.preference.application.PreferenceStore
import com.github.teamjegl.content.preference.application.ReviewAccess
import com.github.teamjegl.content.preference.application.ReviewRelationship
import com.github.teamjegl.content.preference.application.ReviewRelationships
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.preference.domain.ReviewVisibility
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.time.Instant
import java.util.UUID

class ReviewAccessTest {
    private val viewer = newId()
    private val content = newId()
    private val calls = mutableListOf<List<UUID>>()
    private var delayFirstBatch = false
    private val deadlines = mutableListOf<Long?>()
    private val results = mutableMapOf<UUID, ReviewRelationship>()
    private val relationships =
        object : ReviewRelationships {
            override fun lookup(
                viewerId: UUID,
                authorIds: List<UUID>,
                deadlineNanos: Long?,
            ): Map<UUID, ReviewRelationship> {
                assertThat(viewerId).isEqualTo(viewer)
                calls.add(authorIds)
                deadlines.add(deadlineNanos)
                if (delayFirstBatch && calls.size == 1) Thread.sleep(150)
                return results.filterKeys { it in authorIds }
            }
        }
    private val store = mock(PreferenceStore::class.java)
    private val access = ReviewAccess(store, relationships, 500, 750)

    @Test
    fun paddingMustLeaveTimeAfterLookupTimeout() {
        assertThrows<IllegalArgumentException> { ReviewAccess(store, relationships, 500, 500) }
        assertThrows<IllegalArgumentException> { ReviewAccess(store, relationships, 500, 400) }
    }

    @Test
    fun missingAndOwnReviewsBothUseOnePlaceholderAndWaitForTheBudget() {
        val access = ReviewAccess(store, relationships, 1, 50)
        val own = review(ReviewVisibility.PRIVATE, viewer)
        `when`(store.findReview(content, own.reviewId)).thenReturn(own)
        val start = System.nanoTime()
        assertThat(access.single(content, newId(), viewer) { _, visible -> visible }).isFalse()
        assertThat(access.single(content, own.reviewId, viewer) { _, visible -> visible }).isTrue()
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(100_000_000L)
        assertThat(calls).containsExactly(listOf(viewer), listOf(viewer))
    }

    @Test
    fun filtersBeforePagingAndCountsOnlyVisibleReviews() {
        val own = review(ReviewVisibility.PRIVATE, viewer)
        val blocked = review()
        val follower = review(ReviewVisibility.FOLLOWERS)
        val privateReview = review(ReviewVisibility.PRIVATE)
        results[blocked.authorId] = ReviewRelationship(true, true)
        results[follower.authorId] = ReviewRelationship(true, false)
        results[privateReview.authorId] = ReviewRelationship(true, false)
        val candidates = listOf(blocked, own, privateReview, follower)
        val page = access.page(candidates, PageRequest(1, 1), viewer)
        assertThat(page.items).containsExactly(follower)
        assertThat(page.totalElements).isEqualTo(2)
        assertThat(calls.single()).containsExactly(blocked.authorId, privateReview.authorId, follower.authorId)
    }

    @Test
    fun failedBatchDoesNotHideOtherBatchesOrOwnReview() {
        val own = review(ReviewVisibility.FOLLOWERS, viewer)
        val last = review()
        results[last.authorId] = ReviewRelationship(false, false)
        val candidates = List(100) { review() } + own + last
        val page = access.page(candidates, PageRequest(0, 1), viewer)
        assertThat(page.items).containsExactly(own)
        assertThat(page.totalElements).isEqualTo(2)
        assertThat(calls.map { it.size }).containsExactly(100, 1)
        assertThat(deadlines).doesNotContainNull().containsOnly(deadlines.first())
    }

    @Test
    fun expiredSnapshotBudgetSkipsAllBatchesButKeepsOwnReview() {
        val own = review(ReviewVisibility.PRIVATE, viewer)
        val candidates = List(101) { review() } + own
        val page = access.page(candidates, PageRequest(0, 10), viewer, System.nanoTime() - 500_000_000L)
        assertThat(calls).isEmpty()
        assertThat(page.items).containsExactly(own)
        assertThat(page.totalElements).isEqualTo(1)
    }

    @Test
    fun lateResultsAreDiscardedAndRemainingBatchesAreSkipped() {
        val candidates = List(101) { review() }
        results[candidates.first().authorId] = ReviewRelationship(false, false)
        delayFirstBatch = true
        val page = ReviewAccess(store, relationships, 100, 750).page(candidates, PageRequest(0, 10), viewer)
        assertThat(calls.single()).hasSize(100)
        assertThat(page.items).isEmpty()
        assertThat(page.totalElements).isZero()
    }

    private fun review(
        visibility: ReviewVisibility = ReviewVisibility.PUBLIC,
        author: UUID = newId(),
    ) = ContentReview.write(newId(), content, author, "후기", Instant.EPOCH, visibility)
}
