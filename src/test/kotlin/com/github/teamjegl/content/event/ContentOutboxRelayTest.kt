package com.github.teamjegl.content.event

import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.TestKafka
import com.github.teamjegl.content.shared.event.ContentEvents
import com.github.teamjegl.content.shared.event.ContentOutbox
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

@SpringBootTest
class ContentOutboxRelayTest
    @Autowired
    constructor(
        private val outbox: ContentOutbox,
        private val db: JdbcClient,
        private val transactions: TransactionTemplate,
    ) {
        @Test
        fun `committed events are relayed to the contract topic and rolled back ones are not`() {
            val fixture = ContentEventContract.example(TYPE, "valid-basic.json")
            val committed = event(fixture, UUID.fromString("01a22161-fe80-7000-8000-0000000fa001"))
            val rolledBack = event(fixture, UUID.fromString("01a22161-fe80-7000-8000-0000000fa002"))

            transactions.executeWithoutResult { outbox.append(committed) }
            transactions.executeWithoutResult { status ->
                outbox.append(rolledBack)
                status.setRollbackOnly()
            }

            // Other test classes share the database, so the relay may also publish their rows; only ours count.
            val records = consume(setOf(committed.id, rolledBack.id))
            val record = records.single()
            val event = ContentEventContract.verify(record, TYPE)
            assertThat(event.path("id").asText()).isEqualTo(committed.id.toString())
            assertThat(event.path("data").path("version").asInt()).isEqualTo(1)
            assertThat(event.path("data")).isEqualTo(fixture.path("data"))
            await().atMost(Duration.ofSeconds(10)).untilAsserted {
                val published =
                    db
                        .sql("SELECT published_at IS NOT NULL FROM outbox_event WHERE id = ?")
                        .param(committed.id)
                        .query(Boolean::class.java)
                        .single()
                assertThat(published).isTrue()
            }
            val rolledBackRows =
                db
                    .sql("SELECT count(*) FROM outbox_event WHERE id = ?")
                    .param(rolledBack.id)
                    .query(Long::class.java)
                    .single()
            assertThat(rolledBackRows).isZero()
        }

        private fun event(
            fixture: com.fasterxml.jackson.databind.JsonNode,
            id: UUID,
        ) = ContentEvents.build(
            type = TYPE,
            aggregate = "content",
            aggregateId = UUID.fromString(fixture.path("partitionkey").asText()),
            time = Instant.parse(fixture.path("time").asText()),
            data = ContentEventContract.json.convertValue(fixture.path("data"), Map::class.java) as Map<*, *>,
            correlationId = id,
            id = id,
        )

        private fun consume(ids: Set<UUID>): List<ConsumerRecord<String, String>> {
            val properties =
                mapOf(
                    "bootstrap.servers" to TestKafka.container.bootstrapServers,
                    "group.id" to "content-outbox-test",
                    "auto.offset.reset" to "earliest",
                )
            KafkaConsumer(properties, StringDeserializer(), StringDeserializer()).use { consumer ->
                consumer.subscribe(listOf("content.catalog.events"))
                val records = mutableListOf<ConsumerRecord<String, String>>()
                val ours = { record: ConsumerRecord<String, String> ->
                    val id =
                        ContentEventContract.json
                            .readTree(record.value())
                            .path("id")
                            .asText()
                    if (ids.any { it.toString() == id }) records += record
                }
                val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
                while (records.isEmpty() && System.nanoTime() < deadline) {
                    consumer.poll(Duration.ofMillis(500)).forEach(ours)
                }
                consumer.poll(Duration.ofSeconds(2)).forEach(ours)
                return records
            }
        }

        companion object {
            private const val TYPE = "content.catalog.item-registered.v2"

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry, kafka = true)
                registry.add("spring.kafka.bootstrap-servers") { TestKafka.container.bootstrapServers }
            }
        }
    }
