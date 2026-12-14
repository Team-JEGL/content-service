package com.github.teamjegl.content.catalog.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentField
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentEvent
import com.github.teamjegl.content.shared.event.ContentEvents
import java.time.Instant
import java.util.UUID

/**
 * Typed builders for the four `content.catalog.events` types. They are the creation boundary of the contract: every
 * id is a UUID v7, the payload `contentId` is the envelope partition key, and payload values the schema rejects are
 * refused here rather than by a consumer.
 */
object CatalogEvents {
    const val REGISTERED = "content.catalog.item-registered.v2"
    const val UPDATED = "content.catalog.item-updated.v1"
    const val APPROVED = "content.catalog.item-approved.v2"
    const val REJECTED = "content.catalog.item-rejected.v2"
    private const val AGGREGATE = "content"
    private val reasonCode = Regex("^[A-Z][A-Z0-9_]{1,39}$")

    fun registered(
        content: Content,
        id: UUID = newId(),
        traceparent: String? = null,
        correlationId: UUID? = null,
    ): ContentEvent {
        require(content.reviewStatus != ReviewStatus.REJECTED) { "A registration is PENDING or APPROVED" }
        require(content.version == 1) { "A registration is version 1" }
        val data =
            linkedMapOf(
                "contentId" to content.id.toString(),
                "version" to content.version,
                "categoryKey" to content.categoryKey.value,
                "title" to content.title,
                "parentId" to parent(content),
                "visibility" to content.visibility.name,
                "reviewStatus" to content.reviewStatus.name,
                "registeredBy" to principal(content.registeredBy),
                "registeredAt" to content.createdAt.toString(),
            )
        return build(REGISTERED, content.id, content.createdAt, data, id, traceparent, correlationId)
    }

    fun updated(
        content: Content,
        changed: Set<ContentField>,
        id: UUID = newId(),
        traceparent: String? = null,
        correlationId: UUID? = null,
    ): ContentEvent {
        require(changed.isNotEmpty()) { "changedFields must not be empty" }
        require(content.version >= 2) { "An update produces version 2 or later" }
        val data =
            linkedMapOf(
                "contentId" to content.id.toString(),
                "version" to content.version,
                "changedFields" to ContentField.entries.filter(changed::contains).map(ContentField::json),
                "categoryKey" to content.categoryKey.value,
                "title" to content.title,
                "parentId" to parent(content),
                "visibility" to content.visibility.name,
                "reviewStatus" to content.reviewStatus.name,
                "updatedAt" to content.updatedAt.toString(),
            )
        return build(UPDATED, content.id, content.updatedAt, data, id, traceparent, correlationId)
    }

    /** E1-05 review decision PENDING → APPROVED; [reviewedBy] is the actual reviewer. */
    fun approved(
        content: Content,
        reviewedBy: PrincipalRef,
        approvedAt: Instant,
        id: UUID = newId(),
        traceparent: String? = null,
        correlationId: UUID? = null,
    ): ContentEvent {
        require(content.reviewStatus == ReviewStatus.APPROVED) { "An approval requires APPROVED review status" }
        require(content.version >= 2) { "An approval produces version 2 or later" }
        val data =
            linkedMapOf(
                "contentId" to content.id.toString(),
                "version" to content.version,
                "categoryKey" to content.categoryKey.value,
                "visibility" to content.visibility.name,
                "reviewedBy" to principal(reviewedBy),
                "approvedAt" to approvedAt.toString(),
            )
        return build(APPROVED, content.id, approvedAt, data, id, traceparent, correlationId)
    }

    /** E1-05 review decision PENDING → REJECTED. [reason] is a reason key (list pending, Q-09) or null. */
    @Suppress("LongParameterList")
    fun rejected(
        content: Content,
        reviewedBy: PrincipalRef,
        reason: String?,
        rejectedAt: Instant,
        id: UUID = newId(),
        traceparent: String? = null,
        correlationId: UUID? = null,
    ): ContentEvent {
        require(content.reviewStatus == ReviewStatus.REJECTED) { "A rejection requires REJECTED review status" }
        require(content.version >= 2) { "A rejection produces version 2 or later" }
        require(reason == null || reasonCode.matches(reason)) { "reasonCode must be a reason key" }
        val data =
            linkedMapOf(
                "contentId" to content.id.toString(),
                "version" to content.version,
                "reviewedBy" to principal(reviewedBy),
                "reasonCode" to reason,
                "rejectedAt" to rejectedAt.toString(),
            )
        return build(REJECTED, content.id, rejectedAt, data, id, traceparent, correlationId)
    }

    @Suppress("LongParameterList")
    private fun build(
        type: String,
        contentId: UUID,
        time: Instant,
        data: Map<String, Any?>,
        id: UUID,
        traceparent: String?,
        correlationId: UUID?,
    ): ContentEvent {
        require(isUuid7(contentId.toString())) { "contentId must be a UUID v7" }
        return ContentEvents.build(
            type = type,
            aggregate = AGGREGATE,
            aggregateId = contentId,
            time = time,
            data = data,
            correlationId = correlationId,
            traceparent = traceparent,
            id = id,
        )
    }

    private fun parent(content: Content): String? =
        content.parentId?.let { parent ->
            require(isUuid7(parent.toString())) { "parentId must be a UUID v7" }
            parent.toString()
        }

    private fun principal(ref: PrincipalRef) = linkedMapOf("type" to ref.type.name, "id" to ref.id.toString())
}
