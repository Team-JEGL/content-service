package com.github.teamjegl.content.shared.event

import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.domain.newId
import java.time.Instant
import java.util.UUID

/** One CloudEvent ready for the outbox. [envelope] is the structured-mode JSON body. */
data class ContentEvent(
    val id: UUID,
    val topic: String,
    val partitionKey: UUID,
    val time: Instant,
    val envelope: Map<String, Any?>,
)

/** Port for appending events in the caller's database transaction. */
fun interface ContentOutbox {
    fun append(event: ContentEvent)
}

/**
 * Builds Team-JEGL CloudEvent envelopes (platform-common envelope 1.1.0) for content-service events.
 * The topic is the type's `<domain>.<aggregate>` prefix plus `.events`, for example
 * `content.catalog.item-registered.v1` goes to `content.catalog.events`.
 *
 * The aggregate id is both the subject id and the partition key; when the payload carries `<aggregate>Id`, it must be
 * the same value. Event and aggregate ids are UUID v7. Catalog code builds events through `CatalogEvents`, which
 * adds the per-type payload rules.
 */
object ContentEvents {
    const val SOURCE = "/content-service"
    private val typePattern = Regex("^content\\.([a-z]+(?:-[a-z]+)*)\\.[a-z]+(?:-[a-z]+)*\\.v[1-9][0-9]*$")
    private val aggregatePattern = Regex("^[a-z]+(-[a-z]+)*$")
    private val traceparentPattern = Regex("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")

    fun topicOf(type: String): String {
        val match = requireNotNull(typePattern.matchEntire(type)) { "Not a content event type: $type" }
        return "content.${match.groupValues[1]}.events"
    }

    @Suppress("LongParameterList")
    fun build(
        type: String,
        aggregate: String,
        aggregateId: UUID,
        time: Instant,
        data: Map<*, *>,
        correlationId: UUID? = null,
        causationId: UUID? = null,
        traceparent: String? = null,
        id: UUID = newId(),
    ): ContentEvent {
        val topic = topicOf(type)
        require(aggregatePattern.matches(aggregate)) { "Invalid aggregate type: $aggregate" }
        require(isUuid7(id.toString())) { "Event id must be a UUID v7" }
        require(isUuid7(aggregateId.toString())) { "Aggregate id must be a UUID v7" }
        require(traceparent == null || traceparentPattern.matches(traceparent)) { "Invalid traceparent" }
        val payloadId = data["${aggregate}Id"]
        require(payloadId == null || payloadId == aggregateId.toString()) {
            "Payload ${aggregate}Id must equal the partition key"
        }
        val envelope =
            linkedMapOf<String, Any?>(
                "specversion" to "1.0",
                "id" to id.toString(),
                "source" to SOURCE,
                "type" to type,
                "subject" to "$aggregate/$aggregateId",
                "time" to time.toString(),
                "datacontenttype" to "application/json",
                "dataschema" to "urn:team-jegl:contracts:content-service:event:$type",
                "partitionkey" to aggregateId.toString(),
            )
        traceparent?.let { envelope["traceparent"] = it }
        correlationId?.let { envelope["correlationid"] = it.toString() }
        causationId?.let { envelope["causationid"] = it.toString() }
        envelope["data"] = data
        return ContentEvent(id, topic, aggregateId, time, envelope)
    }
}
