package com.github.teamjegl.content.event

import com.github.teamjegl.content.catalog.application.CatalogEvents
import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.catalog.domain.ContentField
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.event.ContentEvent
import com.github.teamjegl.content.shared.event.ContentEvents
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/** The typed factories are the only way catalog code builds events; they enforce the contract at creation. */
class CatalogEventsTest {
    private val contentId = UUID.fromString("01a22161-fe80-7000-8000-00000000d001")
    private val parentId = UUID.fromString("01a22161-fe80-7000-8000-00000000d000")
    private val registrant = PrincipalRef(PrincipalType.USER, UUID.fromString("01a22161-fe80-7000-8000-00000000a001"))
    private val reviewer = PrincipalRef(PrincipalType.USER, UUID.fromString("01a22161-fe80-7000-8000-00000000a002"))
    private val traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

    @Test
    fun `item-registered v2 reproduces the contract example`() {
        val type = "content.catalog.item-registered.v2"
        val fixture = ContentEventContract.example(type, "valid-basic.json")
        val event =
            CatalogEvents.registered(
                content(),
                id = UUID.fromString(fixture.path("id").asText()),
                traceparent = traceparent,
                correlationId = UUID.fromString(fixture.path("correlationid").asText()),
            )
        assertThat(verify(event, type)).isEqualTo(fixture)
    }

    @Test
    fun `item-approved v2 reproduces the contract example`() {
        val type = "content.catalog.item-approved.v2"
        val fixture = ContentEventContract.example(type, "valid-basic.json")
        val approvedAt = Instant.parse(fixture.path("time").asText())
        val approved = content().decideReview(ReviewStatus.APPROVED, approvedAt)
        val event =
            CatalogEvents.approved(
                approved,
                reviewer,
                approvedAt,
                id = UUID.fromString(fixture.path("id").asText()),
                traceparent = traceparent,
                correlationId = UUID.fromString(fixture.path("correlationid").asText()),
            )
        assertThat(verify(event, type)).isEqualTo(fixture)
    }

    @Test
    fun `item-rejected v2 reproduces the contract example`() {
        val type = "content.catalog.item-rejected.v2"
        val fixture = ContentEventContract.example(type, "valid-basic.json")
        val rejectedAt = Instant.parse(fixture.path("time").asText())
        val rejected = content().decideReview(ReviewStatus.REJECTED, rejectedAt)
        val event =
            CatalogEvents.rejected(
                rejected,
                reviewer,
                null,
                rejectedAt,
                id = UUID.fromString(fixture.path("id").asText()),
                traceparent = traceparent,
                correlationId = UUID.fromString(fixture.path("correlationid").asText()),
            )
        assertThat(verify(event, type)).isEqualTo(fixture)
    }

    @Test
    fun `item-updated reproduces the contract example`() {
        val type = "content.catalog.item-updated.v1"
        val fixture = ContentEventContract.example(type, "valid-basic.json")
        val updated =
            content().copy(
                version = 2,
                visibility = Visibility.PRIVATE,
                reviewStatus = ReviewStatus.APPROVED,
                updatedAt = Instant.parse("2026-11-30T09:00:00Z"),
            )
        val event =
            CatalogEvents.updated(
                updated,
                setOf(ContentField.VISIBILITY),
                id = UUID.fromString(fixture.path("id").asText()),
                traceparent = traceparent,
                correlationId = UUID.fromString(fixture.path("correlationid").asText()),
            )
        assertThat(verify(event, type)).isEqualTo(fixture)
    }

    @Test
    fun `review decisions build valid v2 events with entity versions`() {
        val approvedAt = Instant.parse("2026-11-29T14:00:00Z")
        val approvedContent = content().decideReview(ReviewStatus.APPROVED, approvedAt)
        val approved = CatalogEvents.approved(approvedContent, reviewer, approvedAt)
        val approvedJson = verify(approved, "content.catalog.item-approved.v2")
        assertThat(approvedJson.path("data").path("version").asInt()).isEqualTo(2)
        assertThat(
            approvedJson
                .path("data")
                .path("reviewedBy")
                .path("id")
                .asText(),
        ).isEqualTo(reviewer.id.toString())

        val rejectedAt = Instant.parse("2026-11-29T15:00:00Z")
        val rejectedContent = content().decideReview(ReviewStatus.REJECTED, rejectedAt)
        val rejected = CatalogEvents.rejected(rejectedContent, reviewer, null, rejectedAt)
        val rejectedJson = verify(rejected, "content.catalog.item-rejected.v2")
        assertThat(rejectedJson.path("data").path("version").asInt()).isEqualTo(2)
        assertThat(rejectedJson.path("data").path("reasonCode").isNull).isTrue()

        val withReason = CatalogEvents.rejected(rejectedContent, reviewer, "SPAM_CONTENT", rejectedAt)
        val withReasonJson = verify(withReason, "content.catalog.item-rejected.v2")
        assertThat(withReasonJson.path("data").path("version").asInt()).isEqualTo(2)
        assertThat(withReasonJson.path("data").path("reasonCode").asText()).isEqualTo("SPAM_CONTENT")
    }

    @Test
    fun `factories refuse ids that are not uuid v7`() {
        val v4 = UUID.fromString("3f1c2a5e-8f7b-4c2d-9a1e-6b5d4c3b2a10")
        val rejectedAt = Instant.parse("2026-11-29T15:00:00Z")
        assertThrows<IllegalArgumentException> { CatalogEvents.registered(content().copy(id = v4)) }
        assertThrows<IllegalArgumentException> { CatalogEvents.registered(content(), id = v4) }
        assertThrows<IllegalArgumentException> { CatalogEvents.registered(content().copy(parentId = v4)) }
        assertThrows<IllegalArgumentException> {
            val rejected = content().decideReview(ReviewStatus.REJECTED, rejectedAt).copy(id = v4)
            CatalogEvents.rejected(rejected, reviewer, null, rejectedAt)
        }
    }

    @Test
    fun `factories refuse payloads the contract rejects`() {
        val decidedAt = Instant.parse("2026-11-29T15:00:00Z")
        val approved = content().decideReview(ReviewStatus.APPROVED, decidedAt)
        val rejected = content().decideReview(ReviewStatus.REJECTED, decidedAt)
        assertThrows<IllegalArgumentException> { CatalogEvents.updated(content(), emptySet()) }
        assertThrows<IllegalArgumentException> {
            CatalogEvents.registered(content().copy(reviewStatus = ReviewStatus.REJECTED))
        }
        assertThrows<IllegalArgumentException> { CatalogEvents.registered(content().copy(version = 2)) }
        assertThrows<IllegalArgumentException> { CatalogEvents.updated(content(), setOf(ContentField.TITLE)) }
        assertThrows<IllegalArgumentException> { CatalogEvents.approved(content(), reviewer, decidedAt) }
        assertThrows<IllegalArgumentException> {
            CatalogEvents.approved(approved.copy(version = 1), reviewer, decidedAt)
        }
        assertThrows<IllegalArgumentException> { CatalogEvents.rejected(content(), reviewer, null, decidedAt) }
        assertThrows<IllegalArgumentException> {
            CatalogEvents.rejected(rejected.copy(version = 1), reviewer, null, decidedAt)
        }
        assertThrows<IllegalArgumentException> {
            CatalogEvents.rejected(rejected, reviewer, "free text reason", decidedAt)
        }
        assertThrows<IllegalArgumentException> {
            CatalogEvents.registered(content(), traceparent = "not-a-traceparent")
        }
    }

    @Test
    fun `the envelope builder refuses a payload contentId that differs from the partition key`() {
        val other = UUID.fromString("01a22161-fe80-7000-8000-00000000d002")
        assertThrows<IllegalArgumentException> {
            ContentEvents.build(
                "content.catalog.item-registered.v2",
                "content",
                other,
                Instant.EPOCH,
                mapOf("contentId" to contentId.toString()),
            )
        }
        assertThrows<IllegalArgumentException> {
            ContentEvents.build(
                "content.catalog.item-registered.v2",
                "content",
                UUID.fromString("3f1c2a5e-8f7b-4c2d-9a1e-6b5d4c3b2a10"),
                Instant.EPOCH,
                emptyMap<String, Any>(),
            )
        }
    }

    private fun content() =
        Content(
            id = contentId,
            categoryKey = CategoryKey("series"),
            title = "예시 시리즈 시즌 1",
            originalTitle = null,
            description = null,
            parentId = parentId,
            releaseDate = null,
            attributes = ContentAttributes(emptyMap()),
            visibility = Visibility.PUBLIC,
            reviewStatus = ReviewStatus.PENDING,
            registeredBy = registrant,
            version = 1,
            createdAt = Instant.parse("2026-11-29T13:00:00Z"),
            updatedAt = Instant.parse("2026-11-29T13:00:00Z"),
        )

    private fun verify(
        event: ContentEvent,
        type: String,
    ): com.fasterxml.jackson.databind.JsonNode {
        val payload = JsonMapper().writeValueAsString(event.envelope)
        val record = ConsumerRecord(event.topic, 0, 0, event.partitionKey.toString(), payload)
        record.headers().add("content-type", "application/cloudevents+json".toByteArray())
        return ContentEventContract.verify(record, type)
    }
}
