package com.github.teamjegl.content.shared.event

import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Repository
class JdbcContentOutbox(
    private val db: JdbcClient,
    private val mapper: JsonMapper,
) : ContentOutbox {
    /**
     * Must join the caller's transaction so the event commits or rolls back with the business change.
     * Appends for one partition key are serialized until commit (transaction-scoped advisory lock), so a
     * later sequence number of a key never becomes visible before an earlier one; the relay's per-key order
     * therefore survives commit inversion. Rows of different keys may still commit out of sequence order.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun append(event: ContentEvent) {
        val key = event.partitionKey.toString()
        db
            .sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:lock, 0))")
            .param("lock", "outbox_event:$key")
            .query(Int::class.java)
            .single()
        db
            .sql(
                """
                INSERT INTO outbox_event (id, topic, partition_key, payload, created_at)
                VALUES (:id, :topic, :key, :payload, :createdAt)
                """.trimIndent(),
            ).param("id", event.id)
            .param("topic", event.topic)
            .param("key", key)
            .param("payload", mapper.writeValueAsString(event.envelope))
            .param("createdAt", event.time.atOffset(ZoneOffset.UTC))
            .update()
    }
}

/**
 * Relays outbox rows to Kafka at least once; per partition key the first publication of each event is in
 * sequence order.
 *
 * One autocommit statement claims the oldest unpublished row of each key (a lease: claim token plus expiry)
 * and releases every row lock before anything is sent, so no transaction or lock is held while waiting for
 * the broker. A row is published only after the broker acknowledged it and only while this relay's token
 * still owns an unexpired lease; a lost lease or a failed completion leaves the row to be claimed again and
 * re-sent with the same CloudEvent id. A failed send backs the row off exponentially and blocks only later
 * rows of the same key; other keys keep flowing.
 *
 * A relay whose lease was taken over may still hand an already prepared record to the broker, so the same
 * CloudEvent can arrive again later, even after its successor (E1, E2, E1). That is a late duplicate, not a new
 * order: consumers deduplicate by event id and apply only increasing entity versions. Kafka transactional
 * fencing is deliberately not used.
 */
@Component
@ConditionalOnProperty("content.kafka.enabled", havingValue = "true", matchIfMissing = true)
class ContentOutboxRelay(
    private val db: JdbcClient,
    private val kafka: KafkaTemplate<String, String>,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${content.kafka.relay-delay-ms:250}")
    fun publish() {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "Content outbox relay requires autocommit statements; it must not run inside a transaction"
        }
        val token = UUID.randomUUID()
        val sendDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SEND_WINDOW_SECONDS)
        val sends = claimBatch(token).map { row -> row to send(row.record, sendDeadline) }
        val ackDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ACK_WAIT_SECONDS)
        for ((row, future) in sends) {
            val delivered = awaitDelivery(future, ackDeadline)
            try {
                if (delivered) complete(row, token) else retryLater(row, token)
            } catch (e: DataAccessException) {
                log.warn(
                    "Content outbox completion failed: id={} key={} attempts={} delivered={}; lease expiry re-sends it",
                    row.id,
                    row.record.key(),
                    row.attempts,
                    delivered,
                    e,
                )
            }
        }
    }

    // Heads that are claimed or backing off still count as unpublished, so they block their key's successors.
    private fun claimBatch(token: UUID): List<ClaimedRow> =
        db
            .sql(
                """
                WITH candidates AS (
                    SELECT event.id
                    FROM outbox_event event
                    WHERE event.published_at IS NULL
                      AND (event.next_attempt_at IS NULL OR event.next_attempt_at <= statement_timestamp())
                      AND (event.claim_expires_at IS NULL OR event.claim_expires_at <= statement_timestamp())
                      AND NOT EXISTS (
                          SELECT 1 FROM outbox_event prior
                          WHERE prior.partition_key = event.partition_key
                            AND prior.sequence_number < event.sequence_number
                            AND prior.published_at IS NULL
                      )
                    ORDER BY event.sequence_number
                    LIMIT :batchSize
                    FOR UPDATE OF event SKIP LOCKED
                ),
                claimed AS (
                    UPDATE outbox_event event
                    SET claim_token = :token,
                        claim_expires_at = clock_timestamp() + make_interval(secs => :leaseSeconds),
                        attempts = event.attempts + 1
                    FROM candidates
                    WHERE event.id = candidates.id
                    RETURNING event.id, event.topic, event.partition_key, event.payload, event.attempts,
                              event.sequence_number
                )
                SELECT id, topic, partition_key, payload, attempts FROM claimed ORDER BY sequence_number
                """.trimIndent(),
            ).param("batchSize", BATCH_SIZE)
            .param("token", token)
            .param("leaseSeconds", LEASE_SECONDS)
            .query { row, _ ->
                val record =
                    ProducerRecord(row.getString("topic"), row.getString("partition_key"), row.getString("payload"))
                record.headers().add("content-type", "application/cloudevents+json".toByteArray())
                ClaimedRow(row.getObject("id", UUID::class.java), row.getInt("attempts"), record)
            }.list()

    private fun send(
        record: ProducerRecord<String, String>,
        deadline: Long,
    ): CompletableFuture<SendResult<String, String>>? {
        if (deadline - System.nanoTime() <= 0) return null
        return try {
            kafka.send(record)
        } catch (_: KafkaException) {
            null
        } catch (_: org.apache.kafka.common.KafkaException) {
            null
        }
    }

    private fun awaitDelivery(
        future: CompletableFuture<SendResult<String, String>>?,
        deadline: Long,
    ): Boolean {
        if (future == null) return false
        return try {
            future.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            true
        } catch (_: ExecutionException) {
            false
        } catch (_: TimeoutException) {
            false
        } catch (_: CancellationException) {
            false
        }
    }

    // Completion needs the claim token and an unexpired lease (as in social-service): a relay that outlived its
    // lease records nothing, and the row is claimed and sent again with the same CloudEvent id.
    private fun complete(
        row: ClaimedRow,
        token: UUID,
    ) {
        db
            .sql(
                """
                UPDATE outbox_event
                SET published_at = clock_timestamp(), claim_token = NULL, claim_expires_at = NULL
                WHERE id = :id AND claim_token = :token AND published_at IS NULL
                      AND claim_expires_at > clock_timestamp()
                """.trimIndent(),
            ).param("id", row.id)
            .param("token", token)
            .update()
    }

    private fun retryLater(
        row: ClaimedRow,
        token: UUID,
    ) {
        val nextAttemptAt =
            db
                .sql(
                    """
                    UPDATE outbox_event
                    SET next_attempt_at = clock_timestamp() + least(
                            make_interval(secs => :baseSeconds * power(2, least(attempts - 1, :maxExponent))),
                            make_interval(secs => :maxSeconds)),
                        claim_token = NULL,
                        claim_expires_at = NULL
                    WHERE id = :id AND claim_token = :token AND published_at IS NULL
                      AND claim_expires_at > clock_timestamp()
                    RETURNING next_attempt_at
                    """.trimIndent(),
                ).param("id", row.id)
                .param("token", token)
                .param("baseSeconds", BACKOFF_BASE_SECONDS)
                .param("maxExponent", BACKOFF_MAX_EXPONENT)
                .param("maxSeconds", BACKOFF_MAX_SECONDS)
                .query(OffsetDateTime::class.java)
                .optional()
        if (nextAttemptAt.isPresent) {
            log.warn(
                "Content outbox send failed: id={} key={} attempts={}; key blocked until {}",
                row.id,
                row.record.key(),
                row.attempts,
                nextAttemptAt.get(),
            )
        }
    }

    private class ClaimedRow(
        val id: UUID,
        val attempts: Int,
        val record: ProducerRecord<String, String>,
    )

    private companion object {
        const val BATCH_SIZE = 16
        const val LEASE_SECONDS = 120

        // With max.block.ms=5000, all 16 submissions plus the shared ack wait fit in the two-minute lease.
        const val SEND_WINDOW_SECONDS = 85L
        const val ACK_WAIT_SECONDS = 10L

        // 1 s, 2 s, 4 s, ... capped at 5 minutes.
        const val BACKOFF_BASE_SECONDS = 1
        const val BACKOFF_MAX_EXPONENT = 16
        const val BACKOFF_MAX_SECONDS = 300
    }
}
