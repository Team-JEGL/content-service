package com.github.teamjegl.content.catalog.domain

import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class ContentTest {
    private val owner = PrincipalRef(PrincipalType.USER, newId())
    private val other = Viewer(PrincipalRef(PrincipalType.USER, newId()), reviewer = false)
    private val created = Instant.parse("2026-11-29T13:00:00Z")
    private val later = Instant.parse("2026-11-30T09:00:00Z")

    @Test
    fun `registration waits for review and starts at version one`() {
        val content = register()
        assertThat(content.reviewStatus).isEqualTo(ReviewStatus.PENDING)
        assertThat(content.visibility).isEqualTo(Visibility.PUBLIC)
        assertThat(content.version).isEqualTo(1)
        assertThat(content.createdAt).isEqualTo(created).isEqualTo(content.updatedAt)
        assertThat(content.registeredBy).isEqualTo(owner)
    }

    @Test
    fun `only approved public content is visible to other users`() {
        val pending = register()
        assertThat(pending.visibleTo(Viewer(owner, reviewer = false))).isTrue()
        assertThat(pending.visibleTo(other)).isFalse()
        assertThat(pending.visibleTo(other.copy(reviewer = true))).isTrue()
        val approved = pending.copy(reviewStatus = ReviewStatus.APPROVED)
        assertThat(approved.visibleTo(other)).isTrue()
        assertThat(approved.copy(visibility = Visibility.PRIVATE).visibleTo(other)).isFalse()
        assertThat(pending.copy(reviewStatus = ReviewStatus.REJECTED).visibleTo(other)).isFalse()
    }

    @Test
    fun `a review changes only status version and update time`() {
        val pending = register()
        for (status in listOf(ReviewStatus.APPROVED, ReviewStatus.REJECTED)) {
            val decided = pending.decideReview(status, later)
            assertThat(decided).isEqualTo(pending.copy(reviewStatus = status, version = 2, updatedAt = later))
            for (next in listOf(ReviewStatus.APPROVED, ReviewStatus.REJECTED)) {
                assertThrows<ContentConflict> { decided.decideReview(next, later) }
            }
        }
        assertThrows<IllegalArgumentException> { pending.decideReview(ReviewStatus.PENDING, later) }
    }

    @Test
    fun `an update bumps the version and names the changed fields in contract order`() {
        val content = register()
        val change =
            ContentChange(
                visibility = Visibility.PRIVATE,
                title = "새 제목",
                originalTitle = Assign(null),
                description = Assign("설명"),
                releaseDate = Assign(LocalDate.parse("2026-02-01")),
                attributes = mapOf("episodeCount" to BigDecimal(13)),
            )
        val update = requireNotNull(content.update(change, later))
        assertThat(update.changed).containsExactly(
            ContentField.TITLE,
            ContentField.ORIGINAL_TITLE,
            ContentField.DESCRIPTION,
            ContentField.RELEASE_DATE,
            ContentField.ATTRIBUTES,
            ContentField.VISIBILITY,
        )
        val updated = update.content
        assertThat(updated.version).isEqualTo(2)
        assertThat(updated.updatedAt).isEqualTo(later)
        assertThat(updated.createdAt).isEqualTo(created)
        assertThat(updated.originalTitle).isNull()
        assertThat(updated.attributes.values).containsEntry("episodeCount", BigDecimal(13)).containsKey("network")
        assertThat(updated.reviewStatus).isEqualTo(ReviewStatus.PENDING)
    }

    @Test
    fun `an update that changes nothing is not a new version`() {
        val content = register()
        val same =
            ContentChange(
                title = content.title,
                visibility = content.visibility,
                attributes = mapOf("episodeCount" to BigDecimal("12.0")),
                parentId = Assign(content.parentId),
            )
        assertThat(content.update(same, later)).isNull()
        assertThat(content.update(ContentChange(), later)).isNull()
    }

    @Test
    fun `category and parent changes are reported`() {
        val content = register()
        val parent = newId()
        val update =
            requireNotNull(
                content.update(ContentChange(categoryKey = CategoryKey("movie"), parentId = Assign(parent)), later),
            )
        assertThat(update.changed).containsExactly(ContentField.CATEGORY_KEY, ContentField.PARENT_ID)
        assertThat(update.content.parentId).isEqualTo(parent)
        assertThrows<IllegalArgumentException> {
            content.update(ContentChange(parentId = Assign(content.id)), later)
        }
    }

    @Test
    fun `texts are measured in code points and must be storable`() {
        assertThat(ContentText.violation("🎬".repeat(200), 1, 200)).isNull()
        assertThat(ContentText.violation("🎬".repeat(201), 1, 200)).isEqualTo("LENGTH")
        assertThat(ContentText.violation("", 1, 200)).isEqualTo("LENGTH")
        assertThat(ContentText.violation("a\u0000b", 1, 200)).isEqualTo("CHARACTER")
        assertThat(ContentText.violation("a\uD800b", 1, 200)).isEqualTo("CHARACTER")
        assertThrows<IllegalArgumentException> { Content.register(newId(), draft().copy(title = ""), owner, created) }
    }

    @Test
    fun `attributes follow the contract shape`() {
        assertThat(ContentAttributes.violations(mapOf("runtimeMinutes" to BigDecimal(120), "dub" to true))).isEmpty()
        assertThat(ContentAttributes.violations(mapOf("Runtime" to "x"))).containsExactly("Runtime" to "PATTERN")
        assertThat(ContentAttributes.violations(mapOf("note" to "a".repeat(501)))).containsExactly("note" to "LENGTH")
        assertThat(ContentAttributes.violations(mapOf("note" to "\u0000"))).containsExactly("note" to "CHARACTER")
        assertThat(ContentAttributes.violations(mapOf("list" to listOf(1)))).containsExactly("list" to "TYPE")
        val many = (1..51).associate { "k$it" to true }
        assertThat(ContentAttributes.violations(many)).containsExactly("" to "MAX_PROPERTIES")
        assertThrows<IllegalArgumentException> { ContentAttributes(many) }
        val merged = ContentAttributes(mapOf("a" to true)).merge(mapOf("b" to "x"))
        assertThat(merged.values.keys).containsExactly("a", "b")
        val decimal = ContentAttributes(mapOf("n" to BigDecimal("1.50"), "m" to BigDecimal("1.2E+2")))
        assertThat(decimal).isEqualTo(ContentAttributes(mapOf("n" to BigDecimal("1.5"), "m" to BigDecimal(120))))
        assertThat(decimal.values["m"].toString()).isEqualTo("120")
    }

    private fun draft() =
        ContentDraft(
            categoryKey = CategoryKey("series"),
            title = "예시 시리즈 시즌 1",
            originalTitle = "Example",
            description = null,
            parentId = null,
            releaseDate = LocalDate.parse("2026-01-15"),
            attributes = ContentAttributes(mapOf("episodeCount" to BigDecimal(12), "network" to "TV")),
            visibility = Visibility.PUBLIC,
        )

    private fun register() = Content.register(newId(), draft(), owner, created)
}
