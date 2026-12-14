package com.github.teamjegl.content.event

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.shared.event.ContentEvents
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Validates events against the copied `content.catalog.events` contract (e1-v0.1.0), the provisional E4-01
 * `content.preference.events` schemas and envelope 1.1.0.
 */
internal object ContentEventContract {
    val json = ObjectMapper()
    private val factory =
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
            val shared = listOf(schema("cloudevent-envelope-1.1.0"), schema("principal-ref"))
            builder.schemaLoaders { loaders ->
                loaders.schemas(shared.associate { it.path("\$id").asText() to it.toString() })
            }
        }

    /** The contract examples rely on `format` (uuid, date-time) being asserted, not just annotated. */
    private val config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()

    val eventTypes: List<String> =
        File("contracts/events/schemas")
            .listFiles()
            .orEmpty()
            .map { it.name.removeSuffix(".schema.json") }
            .filter { it.startsWith("content.") }
            .sorted()

    fun violations(
        type: String,
        event: JsonNode,
    ): List<String> = factory.getSchema(schema(type), config).validate(event).map { it.message }

    /** Checks a produced Kafka record against its event schema and the Kafka-level contract rules. */
    fun verify(
        record: ConsumerRecord<String, String>,
        type: String,
    ): JsonNode {
        val event = json.readTree(record.value())
        val eventSchema = schema(type)
        assertThat(violations(type, event)).isEmpty()
        assertThat(record.topic()).isEqualTo(eventSchema.path("x-topic").asText())
        val key = event.at(eventSchema.path("x-partition-key").asText()).asText()
        assertThat(record.key()).isEqualTo(key)
        assertThat(event.path("partitionkey").asText()).isEqualTo(key)
        assertThat(event.path("subject").asText()).endsWith("/$key")
        assertThat(
            record
                .headers()
                .lastHeader("content-type")
                .value()
                .decodeToString(),
        ).isEqualTo("application/cloudevents+json")
        return event
    }

    fun example(
        type: String,
        name: String,
    ): JsonNode = json.readTree(File("contracts/events/examples/$type/$name"))

    fun schema(name: String): JsonNode = json.readTree(File("contracts/events/schemas/$name.schema.json"))
}

class ContentEventContractTest {
    @Test
    fun `the contract declares catalog v1 and v2 events and five preference events, each on its topic`() {
        assertThat(ContentEventContract.eventTypes).containsExactly(
            "content.catalog.item-approved.v1",
            "content.catalog.item-approved.v2",
            "content.catalog.item-registered.v1",
            "content.catalog.item-registered.v2",
            "content.catalog.item-rejected.v1",
            "content.catalog.item-rejected.v2",
            "content.catalog.item-updated.v1",
            "content.preference.like-added.v1",
            "content.preference.like-removed.v1",
            "content.preference.review-created.v1",
            "content.preference.review-deleted.v1",
            "content.preference.review-updated.v1",
        )
        ContentEventContract.eventTypes.forEach { type ->
            val schema = ContentEventContract.schema(type)
            val topic = "content.${type.split('.')[1]}.events"
            assertThat(schema.path("x-topic").asText()).isEqualTo(topic)
            assertThat(schema.path("x-producer").asText()).isEqualTo("content-service")
            assertThat(ContentEvents.topicOf(type)).isEqualTo(topic)
        }
    }

    @Test
    fun `catalog v2 and updated v1 events require a positive integer data version`() {
        listOf(
            "content.catalog.item-registered.v2",
            "content.catalog.item-approved.v2",
            "content.catalog.item-rejected.v2",
            "content.catalog.item-updated.v1",
        ).forEach { type ->
            val data = ContentEventContract.schema(type).path("\$defs").path("data")
            assertThat(data.path("required").map { it.asText() }).describedAs(type).contains("version")
            val version = data.path("properties").path("version")
            assertThat(version.path("type").asText()).describedAs(type).isEqualTo("integer")
            assertThat(version.path("minimum").asInt()).describedAs(type).isEqualTo(1)
        }
    }

    @Test
    fun `preference events are E1-D09 v2 state changes with a required version`() {
        ContentEventContract.eventTypes.filter { it.startsWith("content.preference.") }.forEach { type ->
            val data = ContentEventContract.schema(type).path("\$defs").path("data")
            assertThat(data.path("required").map { it.asText() }).describedAs(type).contains("version")
            assertThat(
                data
                    .path("properties")
                    .path("version")
                    .path("minimum")
                    .asInt(),
            ).isEqualTo(1)
            assertThat(data.path("properties").has("body")).isFalse()
        }
    }

    @Test
    fun `the contract has no category event`() {
        assertThat(ContentEventContract.eventTypes).noneMatch { it.contains("category") }
        assertThat(File("contracts/events/schemas").list().orEmpty()).noneMatch { it.startsWith("content.category") }
    }

    @Test
    fun `examples match their declared validity`() {
        ContentEventContract.eventTypes.forEach { type ->
            val examples = File("contracts/events/examples/$type").listFiles().orEmpty()
            assertThat(examples.map { it.name }).contains("valid-basic.json")
            examples.forEach { example ->
                val valid = ContentEventContract.violations(type, ContentEventContract.json.readTree(example)).isEmpty()
                assertThat(valid).describedAs("$type/${example.name}").isEqualTo(example.name.startsWith("valid-"))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "content.catalog.item-registered.v1",
            "content.catalog.item-registered.v2",
            "content.catalog.item-approved.v1",
            "content.catalog.item-approved.v2",
            "content.catalog.item-rejected.v1",
            "content.catalog.item-rejected.v2",
            "content.catalog.item-updated.v1",
            "content.preference.like-added.v1",
            "content.preference.like-removed.v1",
            "content.preference.review-created.v1",
            "content.preference.review-updated.v1",
            "content.preference.review-deleted.v1",
        ],
    )
    fun `the envelope builder reproduces each valid contract example`(type: String) {
        val fixture = ContentEventContract.example(type, "valid-basic.json")
        val built =
            ContentEvents.build(
                type = type,
                aggregate = fixture.path("subject").asText().substringBefore('/'),
                aggregateId = UUID.fromString(fixture.path("partitionkey").asText()),
                time = Instant.parse(fixture.path("time").asText()),
                data = ContentEventContract.json.convertValue(fixture.path("data"), Map::class.java) as Map<*, *>,
                correlationId = fixture.optionalUuid("correlationid"),
                causationId = fixture.optionalUuid("causationid"),
                traceparent = fixture.path("traceparent").takeIf { it.isTextual }?.asText(),
                id = UUID.fromString(fixture.path("id").asText()),
            )
        assertThat(built.topic).isEqualTo(ContentEvents.topicOf(type))
        assertThat(built.partitionKey.toString()).isEqualTo(fixture.path("partitionkey").asText())
        val payload = JsonMapper().writeValueAsString(built.envelope)
        val record = ConsumerRecord(built.topic, 0, 0, built.partitionKey.toString(), payload)
        record.headers().add("content-type", "application/cloudevents+json".toByteArray())
        assertThat(ContentEventContract.verify(record, type)).isEqualTo(fixture)
    }

    @Test
    fun `the builder refuses types outside the content domain`() {
        val id = UUID.fromString("01a22161-fe80-7000-8000-00000000a001")
        assertThrows<IllegalArgumentException> {
            ContentEvents.build("reward.experience.granted.v1", "content", id, Instant.EPOCH, emptyMap<String, Any>())
        }
        assertThrows<IllegalArgumentException> { ContentEvents.topicOf("content.catalog") }
        assertThrows<IllegalArgumentException> {
            ContentEvents.build(TYPE, "Content", id, Instant.EPOCH, emptyMap<String, Any>())
        }
    }

    @Test
    fun `the OpenAPI copy keeps category data driven`() {
        val schemas = OpenApiContract.document().path("components").path("schemas")
        assertThat(schemas.path("CategoryKey").has("enum")).isFalse()
        assertThat(schemas.path("CategoryKey").path("pattern").asText()).isEqualTo("^[a-z][a-z0-9-]{1,39}$")
        val paths = OpenApiContract.document().path("paths")
        assertThat(
            paths
                .path("/api/v1/categories")
                .path("post")
                .path("operationId")
                .asText(),
        ).isEqualTo("createCategory")
        assertThat(
            paths
                .path("/api/v1/categories/{categoryKey}")
                .path("patch")
                .path("operationId")
                .asText(),
        ).isEqualTo("updateCategory")
    }

    private fun JsonNode.optionalUuid(name: String): UUID? {
        val node = path(name)
        return if (node.isTextual) UUID.fromString(node.asText()) else null
    }

    private companion object {
        const val TYPE = "content.catalog.item-registered.v2"
    }
}
