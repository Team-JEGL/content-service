package com.github.teamjegl.content.event

import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentEvents
import com.github.teamjegl.content.shared.event.ContentOutboxRelay
import com.github.teamjegl.content.shared.event.JdbcContentOutbox
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Supplier

private typealias Delivery = CompletableFuture<SendResult<String, String>>

/**
 * Relay claim semantics against real PostgreSQL (the shared [TestDatabase] container, in a private schema so
 * no scheduled relay of a cached Spring context can touch these rows) with a scripted Kafka template.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class ContentOutboxRelayClaimTest {
    private val schema = "relay_claim_" + UUID.randomUUID().toString().replace("-", "")
    private val mapper = JsonMapper.builder().build()
    private lateinit var dataSource: DriverManagerDataSource
    private lateinit var db: JdbcClient
    private lateinit var transactions: TransactionTemplate
    private lateinit var outbox: JdbcContentOutbox

    @BeforeAll
    fun migrate() {
        val properties = mutableMapOf<String, Supplier<Any>>()
        TestDatabase.register(
            object : DynamicPropertyRegistry {
                override fun add(
                    name: String,
                    valueSupplier: Supplier<Any>,
                ) {
                    properties[name] = valueSupplier
                }
            },
        )

        fun property(name: String) = properties.getValue(name).get().toString()
        dataSource =
            DriverManagerDataSource(
                property("spring.datasource.url"),
                property("spring.datasource.username"),
                property("spring.datasource.password"),
            )
        Flyway
            .configure()
            .dataSource(dataSource)
            .schemas(schema)
            .load()
            .migrate()
        dataSource.schema = schema
        db = JdbcClient.create(dataSource)
        transactions = TransactionTemplate(DataSourceTransactionManager(dataSource))
        outbox = JdbcContentOutbox(db, mapper)
    }

    @AfterAll
    fun dropSchema() {
        if (::db.isInitialized) db.sql("DROP SCHEMA $schema CASCADE").update()
    }

    @BeforeEach
    fun clearOutbox() {
        db.sql("TRUNCATE outbox_event").update()
    }

    @Test
    fun `claims only the head of each key so the same key is published in order`() {
        val keyA = newId()
        val keyB = newId()
        val a1 = append(keyA)
        val a2 = append(keyA)
        val b1 = append(keyB)
        val a3 = append(keyA)
        val records = mutableListOf<ProducerRecord<String, String>>()
        val worker =
            relay { record ->
                records += record
                acknowledged()
            }

        worker.publish()
        assertThat(records.map(::eventId)).containsExactly(a1, b1)
        worker.publish()
        worker.publish()
        worker.publish()

        assertThat(records.map(::eventId)).containsExactly(a1, b1, a2, a3)
        val first = records.first()
        assertThat(first.topic()).isEqualTo("content.catalog.events")
        assertThat(first.key()).isEqualTo(keyA.toString())
        assertThat(String(first.headers().lastHeader("content-type").value()))
            .isEqualTo("application/cloudevents+json")
        assertThat(unpublished()).isZero()
    }

    @Test
    fun `waits for Kafka without a transaction or row locks while other workers skip claimed heads`() {
        val keyA = newId()
        val a1 = append(keyA)
        val a2 = append(keyA)
        val b1 = append()
        val submitted = mutableListOf<UUID>()
        val otherWorker = relay { error("No row is eligible while the first batch waits: ${eventId(it)}") }
        val pending =
            object : CompletableFuture<SendResult<String, String>>() {
                override fun get(
                    timeout: Long,
                    unit: TimeUnit,
                ): SendResult<String, String>? {
                    assertThat(unit.toNanos(timeout)).isBetween(0L, TimeUnit.SECONDS.toNanos(10))
                    assertThat(submitted).containsExactly(a1, b1)
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
                    transactions.executeWithoutResult {
                        val locked =
                            db
                                .sql("SELECT id FROM outbox_event WHERE id = :id FOR UPDATE NOWAIT")
                                .param("id", a1)
                                .query(UUID::class.java)
                                .single()
                        assertThat(locked).isEqualTo(a1)
                    }
                    otherWorker.publish()
                    complete(null)
                    return super.get(timeout, unit)
                }
            }
        val worker =
            relay { record ->
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
                submitted += eventId(record)
                if (eventId(record) == a1) pending else acknowledged()
            }

        worker.publish()
        worker.publish()

        assertThat(submitted).containsExactly(a1, b1, a2)
    }

    @Test
    fun `refuses to run inside a transaction`() {
        val worker = relay { error("must not send") }

        assertThatThrownBy { transactions.executeWithoutResult { worker.publish() } }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a failing key backs off and blocks only its own successors`(output: CapturedOutput) {
        val keyA = newId()
        val keyB = newId()
        val a1 = append(keyA, version = 1)
        val a2 = append(keyA, version = 2)
        val b1 = append(keyB, version = 1)
        val b2 = append(keyB, version = 2)
        val sent = mutableListOf<String>()
        val brokenA =
            relay { record ->
                sent += record.value()
                if (eventId(record) == a1) failed("broker down") else acknowledged()
            }

        brokenA.publish()
        brokenA.publish()
        brokenA.publish()

        assertThat(sent.map(::eventId)).containsExactly(a1, b1, b2)
        assertThat(attempts(a1)).isEqualTo(1)
        assertThat(secondsUntilRetry(a1)).isBetween(0.5, 1.5)
        assertThat(output.out).contains("id=$a1", "key=$keyA", "attempts=1")

        expireBackoff(a1)
        val healthy =
            relay { record ->
                sent += record.value()
                acknowledged()
            }
        healthy.publish()
        healthy.publish()

        assertThat(sent.map(::eventId)).containsExactly(a1, b1, b2, a1, a2)
        assertThat(sent[3]).isEqualTo(sent[0])
        assertThat(eventVersion(sent[0])).isEqualTo(1)
        assertThat(eventVersion(sent[3])).isEqualTo(1)
        assertThat(eventVersion(sent[4])).isEqualTo(2)
        assertThat(unpublished()).isZero()
    }

    @Test
    fun `timeouts and synchronous send errors are failures with capped exponential backoff`() {
        val head = append()
        val timingOut =
            relay {
                object : CompletableFuture<SendResult<String, String>>() {
                    override fun get(
                        timeout: Long,
                        unit: TimeUnit,
                    ): SendResult<String, String>? = throw TimeoutException("no ack")
                }
            }
        val throwing =
            relay {
                throw org.apache.kafka.common.errors
                    .TimeoutException("metadata unavailable")
            }

        timingOut.publish()
        assertThat(attempts(head)).isEqualTo(1)
        assertThat(secondsUntilRetry(head)).isBetween(0.5, 1.5)
        expireBackoff(head)
        throwing.publish()
        assertThat(attempts(head)).isEqualTo(2)
        assertThat(secondsUntilRetry(head)).isBetween(1.5, 2.5)
        expireBackoff(head)
        timingOut.publish()
        assertThat(secondsUntilRetry(head)).isBetween(3.5, 4.5)

        db
            .sql("UPDATE outbox_event SET attempts = 10000, next_attempt_at = now() WHERE id = :id")
            .param("id", head)
            .update()
        throwing.publish()
        assertThat(attempts(head)).isEqualTo(10001)
        assertThat(secondsUntilRetry(head)).isBetween(299.0, 300.5)
        assertThat(unpublished()).isEqualTo(1)
    }

    @Test
    fun `reclaims an expired lease and ignores the old owner's late acknowledgement`() {
        val keyA = newId()
        val head = append(keyA)
        val successor = append(keyA)
        val payloads = mutableListOf<String>()
        val recoveringWorker =
            relay { record ->
                payloads += record.value()
                failed("delivery failed")
            }
        val originalWorker =
            relay { record ->
                payloads += record.value()
                expireLease(head)
                recoveringWorker.publish()
                acknowledged()
            }

        originalWorker.publish()

        assertThat(payloads).hasSize(2)
        assertThat(published(head)).isFalse()
        assertThat(attempts(head)).isEqualTo(2)
        relay { error("Backoff must block both the recovered head and its successor") }.publish()

        expireBackoff(head)
        val worker =
            relay { record ->
                payloads += record.value()
                acknowledged()
            }
        worker.publish()
        worker.publish()

        assertThat(payloads.map(::eventId)).containsExactly(head, head, head, successor)
        assertThat(payloads.take(3).distinct()).hasSize(1)
        assertThat(unpublished()).isZero()
    }

    /**
     * Delivery contract: per key the *first* publication order is guaranteed; after a lease takeover an already
     * published event may arrive again, late, with the same CloudEvent id (at-least-once). Consumers deduplicate
     * by id and check that the entity version only increases. Two producers share one partition log here.
     */
    @Test
    fun `a taken-over lease can add a late duplicate but never a new reordering`() {
        val key = newId()
        val e1 = append(key)
        val e2 = append(key)
        val partition = mutableListOf<String>()
        val producerB =
            relay { record ->
                partition += record.value()
                acknowledged()
            }
        var completedByB: String? = null
        val producerA =
            relay { record ->
                // A stalled before submitting E1; its lease expired and B took over, publishing E1 and then E2.
                expireLease(e1)
                producerB.publish()
                producerB.publish()
                completedByB = publishedAt(e1)
                partition += record.value()
                acknowledged()
            }

        producerA.publish()

        assertThat(partition.map(::eventId)).containsExactly(e1, e2, e1)
        assertThat(partition[2]).isEqualTo(partition[0])
        assertThat(publishedAt(e1)).isEqualTo(completedByB)
        val seen = mutableSetOf<UUID>()
        val firstPublications = partition.map(::eventId).filter(seen::add)
        assertThat(firstPublications).containsExactly(e1, e2)
        assertThat(unpublished()).isZero()
    }

    @Test
    fun `a completion after the lease expired is not recorded and the event is sent again`() {
        val head = append()
        val payloads = mutableListOf<String>()
        val slowWorker =
            relay { record ->
                payloads += record.value()
                expireLease(head)
                acknowledged()
            }
        slowWorker.publish()
        assertThat(published(head)).isFalse()

        val failingAfterExpiry =
            relay { record ->
                payloads += record.value()
                expireLease(head)
                failed("late failure")
            }
        failingAfterExpiry.publish()
        // The expired owner cannot set a backoff either; the row is claimable again at once.

        relay { record ->
            payloads += record.value()
            acknowledged()
        }.publish()
        assertThat(published(head)).isTrue()
        assertThat(payloads).hasSize(3)
        assertThat(payloads.distinct()).hasSize(1)
    }

    @Test
    fun `two relays claiming at the same time never send the same head twice`() {
        val keys = (1..12).map { newId() }
        keys.forEach { append(it) }
        val sent = java.util.concurrent.ConcurrentLinkedQueue<UUID>()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val workers =
                (1..2).map {
                    executor.submit {
                        start.await()
                        relay { record ->
                            sent += eventId(record)
                            acknowledged()
                        }.publish()
                    }
                }
            start.countDown()
            workers.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertThat(sent).hasSize(12).doesNotHaveDuplicates()
        assertThat(unpublished()).isZero()
    }

    @Test
    fun `re-sends the same CloudEvent when completion fails after the broker acknowledged`(output: CapturedOutput) {
        val head = append()
        val payloads = mutableListOf<String>()
        val ackThenDbFailure =
            relay { record ->
                payloads += record.value()
                failCompletions()
                acknowledged()
            }

        try {
            ackThenDbFailure.publish()
        } finally {
            db.sql("DROP TRIGGER outbox_event_fail_completion ON outbox_event").update()
        }

        assertThat(published(head)).isFalse()
        assertThat(output.out).contains("id=$head")
        relay { error("The lease still belongs to the first worker") }.publish()

        expireLease(head)
        val worker =
            relay { record ->
                payloads += record.value()
                acknowledged()
            }
        worker.publish()

        assertThat(payloads).hasSize(2)
        assertThat(payloads.distinct()).hasSize(1)
        assertThat(payloads.map(::eventId)).containsOnly(head)
        assertThat(payloads.map(::eventVersion)).containsOnly(1)
        assertThat(published(head)).isTrue()
    }

    @Test
    fun `late committed rows are still published and only same-key appends wait for each other`() {
        val keyA = newId()
        val keyB = newId()
        val appended = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val a1 = newId()
            val slow =
                executor.submit {
                    transactions.executeWithoutResult {
                        outbox.append(event(keyA, a1))
                        appended.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
            assertThat(appended.await(10, TimeUnit.SECONDS)).isTrue()
            val a2 = newId()
            val sameKey = executor.submit { transactions.executeWithoutResult { outbox.append(event(keyA, a2)) } }
            val b1 = append(keyB)

            val sent = mutableListOf<UUID>()
            val worker =
                relay { record ->
                    sent += eventId(record)
                    acknowledged()
                }
            worker.publish()
            assertThat(sent).containsExactly(b1)
            assertThat(sameKey.isDone).isFalse()

            release.countDown()
            slow.get(10, TimeUnit.SECONDS)
            sameKey.get(10, TimeUnit.SECONDS)
            worker.publish()
            worker.publish()

            assertThat(sent).containsExactly(b1, a1, a2)
            assertThat(sequenceOf(a1)).isLessThan(sequenceOf(b1))
            assertThat(unpublished()).isZero()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun append(
        key: UUID = newId(),
        version: Int = 1,
    ): UUID {
        val id = newId()
        transactions.executeWithoutResult { outbox.append(event(key, id, version)) }
        return id
    }

    private fun event(
        key: UUID,
        id: UUID,
        version: Int = 1,
    ) = ContentEvents.build(
        type = "content.catalog.item-registered.v2",
        aggregate = "content",
        aggregateId = key,
        time = Instant.parse("2026-12-11T00:00:00Z"),
        data = mapOf("contentId" to key.toString(), "version" to version),
        id = id,
    )

    private fun relay(send: (ProducerRecord<String, String>) -> Delivery): ContentOutboxRelay {
        @Suppress("UNCHECKED_CAST")
        val kafka = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
        Mockito.`when`(kafka.send(Mockito.any<ProducerRecord<String, String>>())).thenAnswer {
            send(it.getArgument(0))
        }
        return ContentOutboxRelay(db, kafka)
    }

    private fun acknowledged(): Delivery = CompletableFuture.completedFuture(null)

    private fun failed(reason: String): Delivery = CompletableFuture.failedFuture(IllegalStateException(reason))

    private fun eventId(record: ProducerRecord<String, String>): UUID = eventId(record.value())

    private fun eventId(payload: String): UUID = UUID.fromString(mapper.readTree(payload).path("id").asString())

    private fun eventVersion(payload: String): Int =
        mapper
            .readTree(payload)
            .path("data")
            .path("version")
            .asInt()

    /** A real database error on the completing UPDATE, after the broker acknowledged. */
    private fun failCompletions() {
        db
            .sql(
                """
                CREATE OR REPLACE FUNCTION $schema.fail_completion() RETURNS trigger LANGUAGE plpgsql AS
                'BEGIN RAISE EXCEPTION ''injected completion failure''; END'
                """.trimIndent(),
            ).update()
        db
            .sql(
                """
                CREATE TRIGGER outbox_event_fail_completion BEFORE UPDATE ON outbox_event
                FOR EACH ROW WHEN (NEW.published_at IS NOT NULL) EXECUTE FUNCTION $schema.fail_completion()
                """.trimIndent(),
            ).update()
    }

    private fun expireLease(id: UUID) {
        db.sql("UPDATE outbox_event SET claim_expires_at = now() WHERE id = :id").param("id", id).update()
    }

    private fun expireBackoff(id: UUID) {
        db.sql("UPDATE outbox_event SET next_attempt_at = now() WHERE id = :id").param("id", id).update()
    }

    private fun attempts(id: UUID): Int =
        db
            .sql("SELECT attempts FROM outbox_event WHERE id = :id")
            .param("id", id)
            .query(Int::class.java)
            .single()

    private fun secondsUntilRetry(id: UUID): Double =
        db
            .sql(
                """
                SELECT extract(epoch FROM next_attempt_at - clock_timestamp())::float8
                FROM outbox_event WHERE id = :id
                """.trimIndent(),
            ).param("id", id)
            .query(Double::class.java)
            .single()

    private fun publishedAt(id: UUID): String? =
        db
            .sql("SELECT published_at::text FROM outbox_event WHERE id = :id")
            .param("id", id)
            .query { row, _ -> row.getString(1) }
            .single()

    private fun published(id: UUID): Boolean =
        db
            .sql("SELECT published_at IS NOT NULL FROM outbox_event WHERE id = :id")
            .param("id", id)
            .query(Boolean::class.java)
            .single()

    private fun sequenceOf(id: UUID): Long =
        db
            .sql("SELECT sequence_number FROM outbox_event WHERE id = :id")
            .param("id", id)
            .query(Long::class.java)
            .single()

    private fun unpublished(): Long =
        db.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL").query(Long::class.java).single()
}
