package com.github.teamjegl.content.shared.event

import org.apache.kafka.clients.producer.ProducerRecord
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

@Repository
class JdbcContentOutbox(
    private val db: JdbcClient,
    private val mapper: JsonMapper,
) : ContentOutbox {
    /** Must join the caller's transaction so the event commits or rolls back with the business change. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun append(event: ContentEvent) {
        db
            .sql(
                """
                INSERT INTO outbox_event (id, topic, partition_key, payload, created_at)
                VALUES (:id, :topic, :key, :payload, :createdAt)
                """.trimIndent(),
            ).param("id", event.id)
            .param("topic", event.topic)
            .param("key", event.partitionKey.toString())
            .param("payload", mapper.writeValueAsString(event.envelope))
            .param("createdAt", event.time.atOffset(ZoneOffset.UTC))
            .update()
    }
}

/**
 * Relays pending outbox rows to Kafka one at a time in sequence order, so an event never overtakes an earlier
 * event for the same partition key. A row is marked published only after the broker acknowledged it, so a
 * crash in between re-sends the same CloudEvent id (at-least-once; consumers deduplicate by id).
 */
@Component
@ConditionalOnProperty("content.kafka.enabled", havingValue = "true", matchIfMissing = true)
class ContentOutboxRelay(
    private val db: JdbcClient,
    private val kafka: KafkaTemplate<String, String>,
) {
    @Scheduled(fixedDelay = 250)
    @Transactional(rollbackFor = [Exception::class])
    fun publish() {
        val pending =
            db
                .sql(
                    """
                    SELECT id, topic, partition_key, payload FROM outbox_event
                    WHERE published_at IS NULL ORDER BY sequence_number LIMIT 1 FOR UPDATE
                    """.trimIndent(),
                ).query { row, _ ->
                    val record =
                        ProducerRecord(row.getString("topic"), row.getString("partition_key"), row.getString("payload"))
                    row.getObject("id", UUID::class.java) to record
                }.optional()
                .orElse(null) ?: return
        val (id, record) = pending
        record.headers().add("content-type", "application/cloudevents+json".toByteArray())
        kafka.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        db.sql("UPDATE outbox_event SET published_at = clock_timestamp() WHERE id = ?").param(id).update()
    }

    private companion object {
        const val SEND_TIMEOUT_SECONDS = 10L
    }
}
