package com.github.teamjegl.content.preference

import com.github.teamjegl.content.event.ContentEventContract
import com.github.teamjegl.content.preference.application.PreferenceEvents
import com.github.teamjegl.content.preference.domain.ContentLike
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

class PreferenceEventsTest {
    private val now = Instant.parse("2026-12-13T09:00:00Z")
    private val later = now.plusSeconds(60)

    @Test
    fun `a like keeps its id and continues its version across remove and re-add`() {
        val first = ContentLike.first(newId(), newId(), newId(), now)
        assertThat(first.add(later)).isNull()
        val removed = checkNotNull(first.remove(later))
        assertThat(removed.remove(later)).isNull()
        val again = checkNotNull(removed.add(later.plusSeconds(1)))
        assertThat(listOf(first, removed, again).map { it.version }).containsExactly(1, 2, 3)
        assertThat(listOf(first, removed, again).map { it.likeId }.toSet()).hasSize(1)

        val events = listOf(first, removed, again).map { PreferenceEvents.liked(it) }
        assertThat(events.map(::type)).containsExactly(
            PreferenceEvents.LIKE_ADDED,
            PreferenceEvents.LIKE_REMOVED,
            PreferenceEvents.LIKE_ADDED,
        )
        events.forEach(::assertValid)
        assertThat(events.map { it.partitionKey }.toSet()).containsExactly(first.likeId)
        assertThat(events.map { it.topic }.toSet()).containsExactly("content.preference.events")
    }

    @Test
    fun `a like never moves its change time backwards`() {
        val like = ContentLike.first(newId(), newId(), newId(), later)
        assertThat(checkNotNull(like.remove(now)).changedAt).isEqualTo(later)
    }

    @Test
    fun `a review emits created, updated and deleted events without its text`() {
        val created = ContentReview.write(newId(), newId(), newId(), "좋았다", now)
        assertThat(created.edit("좋았다", later)).isNull()
        val edited = checkNotNull(created.edit("다시 봐도 좋았다", later))
        val deleted = edited.delete(later.plusSeconds(1))
        assertThat(deleted.deletedAt).isEqualTo(deleted.updatedAt)
        assertThrows<IllegalStateException> { deleted.delete(later) }
        assertThrows<IllegalStateException> { deleted.edit("x", later) }

        val events = listOf(created, edited, deleted).map { PreferenceEvents.reviewed(it, TRACEPARENT) }
        assertThat(events.map(::type)).containsExactly(
            PreferenceEvents.REVIEW_CREATED,
            PreferenceEvents.REVIEW_UPDATED,
            PreferenceEvents.REVIEW_DELETED,
        )
        events.forEach(::assertValid)
        events.forEach { assertThat(data(it)).doesNotContainKey("body").containsKey("version") }
        assertThat(events.map { data(it)["version"] }).containsExactly(1, 2, 3)
    }

    @Test
    fun `review text must be 1 to 2000 storable code points`() {
        assertThrows<IllegalArgumentException> { ContentReview.write(newId(), newId(), newId(), "", now) }
        assertThrows<IllegalArgumentException> { ContentReview.write(newId(), newId(), newId(), "a\u0000", now) }
        assertThrows<IllegalArgumentException> {
            ContentReview.write(newId(), newId(), newId(), "가".repeat(2001), now)
        }
        assertThat(ContentReview.write(newId(), newId(), newId(), "😀".repeat(2000), now).version).isEqualTo(1)
    }

    private fun type(event: ContentEvent) = event.envelope["type"] as String

    @Suppress("UNCHECKED_CAST")
    private fun data(event: ContentEvent) = event.envelope["data"] as Map<String, Any?>

    private fun assertValid(event: ContentEvent) {
        val node = ContentEventContract.json.readTree(JsonMapper().writeValueAsString(event.envelope))
        assertThat(ContentEventContract.violations(type(event), node)).describedAs(type(event)).isEmpty()
    }

    private companion object {
        const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    }
}
